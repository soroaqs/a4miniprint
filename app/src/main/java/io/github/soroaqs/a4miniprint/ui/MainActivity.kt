package io.github.soroaqs.a4miniprint.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import io.github.soroaqs.a4miniprint.R
import io.github.soroaqs.a4miniprint.config.PrintConfig
import io.github.soroaqs.a4miniprint.config.PrintPreset
import io.github.soroaqs.a4miniprint.data.IdPhotoOutput
import io.github.soroaqs.a4miniprint.data.IdPhotoSize
import io.github.soroaqs.a4miniprint.data.PhotoMetadata
import io.github.soroaqs.a4miniprint.data.PhotoFitMode
import io.github.soroaqs.a4miniprint.data.PhotoResolutionMode
import io.github.soroaqs.a4miniprint.data.PhotoSourceType
import io.github.soroaqs.a4miniprint.data.PrintLayoutMode
import io.github.soroaqs.a4miniprint.data.PrintTaskMode
import io.github.soroaqs.a4miniprint.databinding.ActivityMainBinding
import io.github.soroaqs.a4miniprint.image.IdPhotoSheetExporter
import io.github.soroaqs.a4miniprint.image.ImageMetadataLoader
import io.github.soroaqs.a4miniprint.image.PdfMetadataLoader
import io.github.soroaqs.a4miniprint.image.PdfSource
import io.github.soroaqs.a4miniprint.image.PreviewBitmapLoader
import io.github.soroaqs.a4miniprint.layout.ColumnSplitLayoutPlanner
import io.github.soroaqs.a4miniprint.layout.PrintLayoutPlanner
import io.github.soroaqs.a4miniprint.print.PrintJobSubmitter
import io.github.soroaqs.a4miniprint.share.ShareIntentParser
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val config = PrintConfig()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    private lateinit var binding: ActivityMainBinding
    private lateinit var metadataLoader: ImageMetadataLoader
    private lateinit var pdfMetadataLoader: PdfMetadataLoader
    private lateinit var layoutPlanner: PrintLayoutPlanner
    private lateinit var columnSplitLayoutPlanner: ColumnSplitLayoutPlanner
    private lateinit var previewBitmapLoader: PreviewBitmapLoader
    private lateinit var printJobSubmitter: PrintJobSubmitter
    private lateinit var shareIntentParser: ShareIntentParser

    private var selectedPhotos: List<PhotoMetadata> = emptyList()
    private var selectedPdf: PdfSource? = null
    private var previewBitmap: Bitmap? = null
    private var previewLoadGeneration = 0
    private var idPreviewBitmap: Bitmap? = null
    private var idPreviewGeneration = 0
    private var selectedPreset: PrintPreset = config.defaultPreset
    private var layoutMode: PrintLayoutMode = config.defaultLayoutMode
    private var taskMode: PrintTaskMode = config.defaultTaskMode
    private var columnCount: Int = config.defaultColumnCount
    // 每个源页一份切分线；图片只有一项，PDF 每页各自独立。
    private var splitPositionsByPage: MutableList<MutableList<Int>> =
        mutableListOf(defaultSplitPositions(config.defaultColumnCount).toMutableList())
    private var previewPageIndex: Int = 0
    private var splitFitMode: PhotoFitMode = PhotoFitMode.CONTAIN
    private var fitMode: PhotoFitMode = config.defaultFitMode
    private var resolutionMode: PhotoResolutionMode = config.defaultResolutionMode
    private var idPhotoSize: IdPhotoSize = config.defaultIdPhotoSize
    private var idOutputMode: IdPhotoOutput = IdPhotoOutput.SHEET
    // 重建后的来源异步恢复期间为 true；期间收到的导出请求会被挂起。
    private var restoringSource = false
    // 挂起的导出请求：系统在选中保存位置的瞬间就创建了目标文件，
    // 等来源与构图恢复完成后自动继续，避免丢弃用户的保存。
    private var pendingExport: PendingExport? = null
    // 重建恢复的取景框构图（归一化裁切区域），等预览图加载后应用到取景框。
    private var pendingCropRect: RectF? = null

    private data class PendingExport(
        val uri: Uri,
        val size: IdPhotoSize,
        val mode: IdPhotoOutput,
        val cropRect: RectF?
    )

    private val documentsPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) {
            handlePickedDocuments(uris)
        }
    }

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("image/jpeg")
    ) { uri ->
        if (uri != null) {
            runIdPhotoExport(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        metadataLoader = ImageMetadataLoader(contentResolver)
        pdfMetadataLoader = PdfMetadataLoader(contentResolver, cacheDir)
        previewBitmapLoader = PreviewBitmapLoader(contentResolver, config)
        layoutPlanner = PrintLayoutPlanner(config)
        columnSplitLayoutPlanner = ColumnSplitLayoutPlanner(config)
        printJobSubmitter = PrintJobSubmitter(this, config)
        shareIntentParser = ShareIntentParser()

        setupMainUi()
        if (savedInstanceState == null) {
            // 只在冷启动清理旧的 PDF 临时副本；旋转屏幕时可能还有打印任务
            // 正在使用当前副本，不能顺手删掉。
            executor.execute { pdfMetadataLoader.clearCachedPdfs() }
            handleShareIntent(intent)
        } else if (!restoreSavedState(savedInstanceState)) {
            // 没有可恢复的输入（重建前未选择文件）：退回原行为。
            handleShareIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        releasePreviewBitmap()
        releaseIdPreview()
        executor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /**
     * 旋转 / 分屏等配置变更会销毁重建 Activity。
     * 把来源 URI 与全部选项写入实例状态，重建后重新载入（URI 授权对包有效，
     * 同一会话内重建不失效）；取景框构图不跨重建保留，恢复后重置居中。
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        val uris = ArrayList<Uri>()
        val isPdf = selectedPdf != null
        if (isPdf) {
            selectedPdf?.resolvedUri?.let { uris.add(it) }
            outState.putInt(STATE_SOURCE_PAGE_COUNT, selectedPdf?.pageCount ?: 0)
        } else {
            selectedPhotos.forEach { uris.add(it.uri) }
        }
        if (uris.isEmpty()) {
            return
        }

        outState.putParcelableArrayList(STATE_SOURCE_URIS, uris)
        outState.putBoolean(STATE_SOURCE_IS_PDF, isPdf)
        outState.putString(STATE_TASK_MODE, taskMode.name)
        outState.putString(STATE_PRESET, selectedPreset.name)
        outState.putString(STATE_LAYOUT_MODE, layoutMode.name)
        outState.putString(STATE_FIT_MODE, fitMode.name)
        outState.putString(STATE_RESOLUTION_MODE, resolutionMode.name)
        outState.putInt(STATE_COLUMN_COUNT, columnCount)
        outState.putString(STATE_SPLIT_FIT_MODE, splitFitMode.name)
        outState.putInt(STATE_PREVIEW_PAGE, previewPageIndex)
        outState.putString(STATE_ID_SIZE, idPhotoSize.name)
        outState.putString(STATE_ID_OUTPUT, idOutputMode.name)
        outState.putInt(STATE_SPLIT_PAGE_COUNT, splitPositionsByPage.size)
        outState.putIntegerArrayList(STATE_SPLIT_POSITIONS, ArrayList(splitPositionsByPage.flatten()))
        // 取景框构图（归一化裁切区域）：恢复后重放到取景框，并供挂起导出使用。
        binding.idCropView.getCropRect()?.let { rect ->
            outState.putFloatArray(
                STATE_CROP_RECT,
                floatArrayOf(rect.left, rect.top, rect.right, rect.bottom)
            )
        }
        pendingExport?.let { pending ->
            outState.putParcelable(STATE_PENDING_URI, pending.uri)
            outState.putString(STATE_PENDING_SIZE, pending.size.name)
            outState.putString(STATE_PENDING_MODE, pending.mode.name)
        }
    }

    /**
     * 恢复实例状态：先还原全部选项并同步控件，再异步重新载入来源。
     * 返回是否有可恢复的输入。
     */
    private fun restoreSavedState(state: Bundle): Boolean {
        val uris = state.getParcelableArrayList<Uri>(STATE_SOURCE_URIS)
        if (uris == null || uris.isEmpty()) {
            return false
        }

        taskMode = enumOrDefault(state.getString(STATE_TASK_MODE), config.defaultTaskMode)
        selectedPreset = enumOrDefault(state.getString(STATE_PRESET), config.defaultPreset)
        layoutMode = enumOrDefault(state.getString(STATE_LAYOUT_MODE), config.defaultLayoutMode)
        fitMode = enumOrDefault(state.getString(STATE_FIT_MODE), config.defaultFitMode)
        resolutionMode = enumOrDefault(
            state.getString(STATE_RESOLUTION_MODE),
            config.defaultResolutionMode
        )
        splitFitMode = enumOrDefault(state.getString(STATE_SPLIT_FIT_MODE), PhotoFitMode.CONTAIN)
        columnCount = state.getInt(STATE_COLUMN_COUNT, config.defaultColumnCount)
        previewPageIndex = state.getInt(STATE_PREVIEW_PAGE, 0)
        idPhotoSize = enumOrDefault(state.getString(STATE_ID_SIZE), config.defaultIdPhotoSize)
        idOutputMode = enumOrDefault(state.getString(STATE_ID_OUTPUT), IdPhotoOutput.SHEET)

        // 同步控件到恢复值（监听器副作用会把逐页切分线重置，随后重新套用保存值）。
        binding.taskModeGroup.check(taskModeRadioId(taskMode))
        binding.columnCountGroup.check(columnCountRadioId(columnCount))
        binding.layoutModeGroup.check(layoutModeRadioId(layoutMode))
        binding.fitModeGroup.check(fitModeRadioId(fitMode))
        binding.resolutionModeGroup.check(resolutionRadioId(resolutionMode))
        binding.splitFitModeGroup.check(splitFitRadioId(splitFitMode))
        binding.idSizeGroup.check(idSizeRadioId(idPhotoSize))
        binding.idOutputGroup.check(idOutputRadioId(idOutputMode))
        binding.photoSizeSpinner.setSelection(PrintPreset.entries.indexOf(selectedPreset))

        val pageCount = state.getInt(STATE_SPLIT_PAGE_COUNT, 0)
        val flat = state.getIntegerArrayList(STATE_SPLIT_POSITIONS)
        if (pageCount > 0 && flat != null && flat.size == pageCount * (columnCount - 1)) {
            splitPositionsByPage = flat
                .chunked(columnCount - 1)
                .map { it.toMutableList() }
                .toMutableList()
        }

        if (state.getBoolean(STATE_SOURCE_IS_PDF)) {
            val savedPageCount = state.getInt(STATE_SOURCE_PAGE_COUNT, -1)
            restoringSource = true
            loadPdfMetadata(
                uris.first(),
                previousPageCountHint = if (savedPageCount > 0) savedPageCount else null,
                clearCache = false
            )
        } else {
            restoringSource = true
            loadMetadata(uris)
        }
        // 构图在载入调用之后写入：loadMetadata 会清掉旧构图，避免被它清掉。
        state.getFloatArray(STATE_CROP_RECT)?.let { values ->
            if (values.size == 4) {
                pendingCropRect = RectF(values[0], values[1], values[2], values[3])
            }
        }
        // 上一次重建时挂起的导出请求也一并恢复，避免残留 0 字节文件。
        @Suppress("DEPRECATION")
        val pendingUri = state.getParcelable<Uri>(STATE_PENDING_URI)
        if (pendingUri != null) {
            pendingExport = PendingExport(
                uri = pendingUri,
                size = enumOrDefault(state.getString(STATE_PENDING_SIZE), config.defaultIdPhotoSize),
                mode = enumOrDefault(state.getString(STATE_PENDING_MODE), IdPhotoOutput.SHEET),
                cropRect = pendingCropRect
            )
        }
        updateTaskModeSections()
        updateSplitLineControls()
        return true
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(name: String?, default: T): T {
        return try {
            enumValueOf<T>(name ?: "")
        } catch (_: Exception) {
            default
        }
    }

    private fun taskModeRadioId(mode: PrintTaskMode): Int = when (mode) {
        PrintTaskMode.COLUMN_SPLIT -> R.id.task_split_radio
        PrintTaskMode.ID_PHOTO_SHEET -> R.id.task_idphoto_radio
        else -> R.id.task_photo_radio
    }

    private fun columnCountRadioId(count: Int): Int = when (count) {
        2 -> R.id.column_count_2_radio
        4 -> R.id.column_count_4_radio
        else -> R.id.column_count_3_radio
    }

    private fun layoutModeRadioId(mode: PrintLayoutMode): Int = when (mode) {
        PrintLayoutMode.SINGLE_PER_PAGE -> R.id.mode_single_radio
        else -> R.id.mode_grid_radio
    }

    private fun fitModeRadioId(mode: PhotoFitMode): Int = when (mode) {
        PhotoFitMode.COVER -> R.id.fit_cover_radio
        else -> R.id.fit_contain_radio
    }

    private fun resolutionRadioId(mode: PhotoResolutionMode): Int = when (mode) {
        PhotoResolutionMode.ORIGINAL -> R.id.resolution_original_radio
        else -> R.id.resolution_print_radio
    }

    private fun splitFitRadioId(mode: PhotoFitMode): Int = when (mode) {
        PhotoFitMode.FILL -> R.id.split_fit_fill_radio
        else -> R.id.split_fit_contain_radio
    }

    private fun idSizeRadioId(size: IdPhotoSize): Int = when (size) {
        IdPhotoSize.ID_2INCH -> R.id.id_size_2in_radio
        IdPhotoSize.ID_2IN_LARGE -> R.id.id_size_2in_large_radio
        else -> R.id.id_size_1in_radio
    }

    private fun idOutputRadioId(mode: IdPhotoOutput): Int = when (mode) {
        IdPhotoOutput.SINGLE -> R.id.id_output_single_radio
        else -> R.id.id_output_sheet_radio
    }

    private fun setupMainUi() {
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            null
        }
        binding.versionText.text = getString(
            R.string.app_version,
            versionName ?: "unknown"
        )
        binding.selectedCountText.text = getString(R.string.selected_count, selectedPhotos.size)

        binding.taskModeGroup.setOnCheckedChangeListener { _, checkedId ->
            taskMode = when (checkedId) {
                R.id.task_split_radio -> PrintTaskMode.COLUMN_SPLIT
                R.id.task_idphoto_radio -> PrintTaskMode.ID_PHOTO_SHEET
                else -> PrintTaskMode.PHOTO_LAYOUT
            }
            updateTaskModeSections()
            refreshPreviewForTaskMode()
        }

        binding.columnCountGroup.setOnCheckedChangeListener { _, checkedId ->
            columnCount = when (checkedId) {
                R.id.column_count_2_radio -> 2
                R.id.column_count_4_radio -> 4
                else -> 3
            }
            // 栏数变化后旧切分线无法沿用，所有页都回到等分。
            resetSplitPositionsForAllPages()
            updateSplitLineControls()
        }

        setSeekProgressListener(binding.splitLine1Seek) { progress ->
            updateSplitPosition(0, progress)
        }

        setSeekProgressListener(binding.splitLine2Seek) { progress ->
            updateSplitPosition(1, progress)
        }

        setSeekProgressListener(binding.splitLine3Seek) { progress ->
            updateSplitPosition(2, progress)
        }

        binding.splitPrevPageButton.setOnClickListener {
            showPreviewPage(previewPageIndex - 1)
        }

        binding.splitNextPageButton.setOnClickListener {
            showPreviewPage(previewPageIndex + 1)
        }

        binding.splitFitModeGroup.setOnCheckedChangeListener { _, checkedId ->
            splitFitMode = when (checkedId) {
                R.id.split_fit_fill_radio -> PhotoFitMode.FILL
                else -> PhotoFitMode.CONTAIN
            }
        }

        binding.selectDocumentsButton.setOnClickListener {
            documentsPicker.launch(arrayOf(MIME_IMAGE, MIME_PDF))
        }

        binding.idSizeGroup.setOnCheckedChangeListener { _, checkedId ->
            idPhotoSize = when (checkedId) {
                R.id.id_size_2in_radio -> IdPhotoSize.ID_2INCH
                R.id.id_size_2in_large_radio -> IdPhotoSize.ID_2IN_LARGE
                else -> IdPhotoSize.ID_1INCH
            }
            updateIdNoteAndButton()
        }

        binding.idOutputGroup.setOnCheckedChangeListener { _, checkedId ->
            idOutputMode = when (checkedId) {
                R.id.id_output_single_radio -> IdPhotoOutput.SINGLE
                else -> IdPhotoOutput.SHEET
            }
            updateIdNoteAndButton()
        }

        binding.layoutModeGroup.setOnCheckedChangeListener { _, checkedId ->
            layoutMode = when (checkedId) {
                R.id.mode_single_radio -> PrintLayoutMode.SINGLE_PER_PAGE
                else -> PrintLayoutMode.A4_GRID
            }
        }

        binding.fitModeGroup.setOnCheckedChangeListener { _, checkedId ->
            fitMode = when (checkedId) {
                R.id.fit_cover_radio -> PhotoFitMode.COVER
                else -> PhotoFitMode.CONTAIN
            }
        }

        binding.resolutionModeGroup.setOnCheckedChangeListener { _, checkedId ->
            resolutionMode = when (checkedId) {
                R.id.resolution_original_radio -> PhotoResolutionMode.ORIGINAL
                else -> PhotoResolutionMode.PRINT_300_DPI
            }
        }

        binding.printButton.setOnClickListener {
            onPrimaryActionClicked()
        }

        setupPhotoSizeSpinner()
        binding.idCropView.onPageScrollBy = { dy ->
            binding.root.scrollBy(0, dy)
        }
        updateTaskModeSections()
        updateSplitLineControls()
    }

    private fun setupPhotoSizeSpinner() {
        val presets = PrintPreset.entries
        // 必须用 4 参构造指定 text1：3 参构造会把条目根 View 强转成 TextView，
        // 而自定义条目根是 LinearLayout。
        val adapter = object : ArrayAdapter<String>(
            this,
            R.layout.item_photo_size_selected,
            android.R.id.text1,
            presets.map { getString(it.labelRes) }
        ) {
            override fun getDropDownView(
                position: Int,
                convertView: View?,
                parent: ViewGroup
            ): View {
                val view = super.getDropDownView(position, convertView, parent)
                // 勾选放在文字左侧，避免默认样式把勾选推到整行最右端。
                view.findViewById<ImageView>(R.id.photo_size_check)?.visibility =
                    if (position == binding.photoSizeSpinner.selectedItemPosition) {
                        View.VISIBLE
                    } else {
                        View.INVISIBLE
                    }
                return view
            }
        }
        adapter.setDropDownViewResource(R.layout.item_photo_size_dropdown)

        selectedPreset = config.defaultPreset
        binding.photoSizeSpinner.adapter = adapter
        binding.photoSizeSpinner.setSelection(presets.indexOf(selectedPreset))
        binding.photoSizeSpinner.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    selectedPreset = presets[position]
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
    }

    private fun setSeekProgressListener(
        seekBar: SeekBar,
        onProgressChanged: (Int) -> Unit
    ) {
        seekBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    if (fromUser) {
                        onProgressChanged(progress)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            }
        )
    }

    private fun defaultSplitPositions(columnCount: Int): List<Int> {
        return (1 until columnCount).map { index ->
            index * 1000 / columnCount
        }
    }

    /**
     * 栏数变化时重建全部源页的切分线，旧线无法按新栏数沿用。
     */
    private fun resetSplitPositionsForAllPages() {
        val pageCount = splitPositionsByPage.size.coerceAtLeast(1)
        splitPositionsByPage = MutableList(pageCount) {
            defaultSplitPositions(columnCount).toMutableList()
        }
    }

    /**
     * 载入新输入时清空旧的逐页切分线，全部回到等分。
     */
    private fun resetSplitPositionsForSelection(pageCount: Int) {
        previewPageIndex = 0
        splitPositionsByPage = MutableList(pageCount.coerceAtLeast(1)) {
            defaultSplitPositions(columnCount).toMutableList()
        }
    }

    private fun currentSplitPositions(): MutableList<Int> {
        return splitPositionsByPage.getOrNull(previewPageIndex)
            ?: splitPositionsByPage.first()
    }

    private fun updateTaskModeSections() {
        val isPhotoMode = taskMode == PrintTaskMode.PHOTO_LAYOUT
        val isIdMode = taskMode == PrintTaskMode.ID_PHOTO_SHEET
        binding.photoOptionsSection.visibility = if (isPhotoMode) View.VISIBLE else View.GONE
        binding.splitOptionsSection.visibility =
            if (taskMode == PrintTaskMode.COLUMN_SPLIT) View.VISIBLE else View.GONE
        binding.idOptionsSection.visibility = if (isIdMode) View.VISIBLE else View.GONE

        // PDF 只用于分栏拆印：锁定照片类选项，固定 300DPI，并提示逐页切分线。
        val isPdf = selectedPhotos.firstOrNull()?.sourceType == PhotoSourceType.PDF_PAGE
        binding.taskPhotoRadio.isEnabled = !isPdf
        binding.taskIdphotoRadio.isEnabled = !isPdf
        // 输出精度对照片排版与图片分栏有效；PDF（固定 300DPI）与证件照导出（固定规格）隐藏。
        binding.resolutionSection.visibility =
            if (!isPdf && taskMode != PrintTaskMode.ID_PHOTO_SHEET) View.VISIBLE else View.GONE
        binding.splitPdfNoteText.visibility = if (isPdf) View.VISIBLE else View.GONE

        if (isIdMode) {
            updateIdNoteAndButton()
        } else {
            binding.printButton.setText(R.string.start_print)
        }
        updatePageNavigation()
    }

    /**
     * 证件照模式的说明行与导出按钮文案随尺寸和输出形态联动。
     */
    private fun updateIdNoteAndButton() {
        if (taskMode != PrintTaskMode.ID_PHOTO_SHEET) {
            return
        }

        // 取景框比例随尺寸变化；1寸与2寸同为 5:7，切换保留构图。
        binding.idCropView.setFrameAspect(
            idPhotoSize.bareWidthMm / idPhotoSize.bareHeightMm
        )

        when (idOutputMode) {
            IdPhotoOutput.SHEET -> {
                val spec = IdPhotoSheetExporter.sheetSpec(idPhotoSize, config)
                binding.idOutputSheetRadio.text = getString(
                    R.string.id_output_sheet_format,
                    spec.columns,
                    spec.rows
                )
                binding.idNoteText.text = getString(
                    R.string.id_note_sheet_format,
                    spec.columns,
                    spec.rows,
                    spec.columns * spec.rows
                )
                binding.printButton.setText(R.string.id_export_sheet)
            }
            IdPhotoOutput.SINGLE -> {
                val pixels = IdPhotoSheetExporter.singlePixels(idPhotoSize, config)
                binding.idNoteText.text = getString(
                    R.string.id_note_single_format,
                    pixels.first,
                    pixels.second
                )
                binding.printButton.setText(R.string.id_export_single)
            }
        }
    }

    /**
     * PDF 多页时显示翻页按钮，切分线滑杆只编辑当前页。
     */
    private fun updatePageNavigation() {
        val pageCount = selectedPdf?.pageCount ?: 0
        val showNavigation = pageCount > 1
        binding.splitPageNav.visibility = if (showNavigation) View.VISIBLE else View.GONE
        if (!showNavigation) {
            return
        }

        binding.splitPageIndicatorText.text = getString(
            R.string.pdf_page_indicator,
            previewPageIndex + 1,
            pageCount
        )
        binding.splitPrevPageButton.isEnabled = previewPageIndex > 0
        binding.splitNextPageButton.isEnabled = previewPageIndex < pageCount - 1
    }

    private fun updateSplitLineControls() {
        updateSplitSliderValues()
        binding.splitPreview.update(
            bitmap = previewBitmap,
            positions = currentSplitPositions().take(columnCount - 1)
        )
        updatePageNavigation()
    }

    /**
     * 只更新滑杆数值，不动预览上的红线。
     *
     * 翻页时要等新预览图加载完成，再让红线、滑杆一起切到新页，
     * 避免红线先于图片跳到新位置。
     */
    private fun updateSplitSliderValues() {
        val positions = currentSplitPositions()
        val lineCount = columnCount - 1
        val lineViews = listOf(
            binding.splitLine1Label to binding.splitLine1Seek,
            binding.splitLine2Label to binding.splitLine2Seek,
            binding.splitLine3Label to binding.splitLine3Seek
        )

        lineViews.forEachIndexed { index, (label, seekBar) ->
            val visible = index < lineCount
            label.visibility = if (visible) View.VISIBLE else View.GONE
            seekBar.visibility = if (visible) View.VISIBLE else View.GONE

            if (visible) {
                seekBar.progress = positions[index]
            }
        }
    }

    private fun updateSplitPosition(index: Int, progress: Int) {
        val positions = currentSplitPositions()
        if (index >= positions.size) {
            return
        }

        val previous = positions.getOrNull(index - 1) ?: 1
        val next = positions.getOrNull(index + 1) ?: 999
        positions[index] = progress.coerceIn(previous + 1, next - 1)
        updateSplitLineControls()
    }

    /**
     * 只维护一份预览 Bitmap，主界面和分享弹窗共享同一个对象。
     * 替换或清理前先把所有 View 引用切走，再回收旧 Bitmap，避免预览控件使用已回收对象。
     */
    private fun setPreviewBitmap(bitmap: Bitmap?) {
        if (previewBitmap === bitmap) {
            return
        }

        val oldBitmap = previewBitmap
        previewBitmap = bitmap
        binding.splitPreview.update(
            bitmap = bitmap,
            positions = currentSplitPositions().take(columnCount - 1)
        )
        oldBitmap?.recycle()
    }

    private fun releasePreviewBitmap() {
        previewLoadGeneration++
        setPreviewBitmap(null)
    }

    private fun refreshPreviewForTaskMode() {
        when (taskMode) {
            PrintTaskMode.COLUMN_SPLIT -> {
                releaseIdPreview()
                loadSplitPreviewBitmap()
            }
            PrintTaskMode.ID_PHOTO_SHEET -> {
                releasePreviewBitmap()
                loadIdPreviewBitmap()
            }
            else -> {
                releasePreviewBitmap()
                releaseIdPreview()
            }
        }
    }

    /**
     * 证件照模式预览：与分栏预览分开持有，加载结果带代际校验。
     */
    private fun loadIdPreviewBitmap() {
        val photo = selectedPhotos.singleOrNull() ?: run {
            setIdPreviewBitmap(null)
            return
        }

        val generation = ++idPreviewGeneration
        executor.execute {
            val bitmap = try {
                previewBitmapLoader.load(photo)
            } catch (_: Exception) {
                null
            }

            mainHandler.post {
                if (isDestroyed || isFinishing || generation != idPreviewGeneration) {
                    bitmap?.recycle()
                    return@post
                }
                setIdPreviewBitmap(bitmap)
                // 恢复保存的构图（旋转 / 分屏后的取景框状态）。
                pendingCropRect?.let { rect ->
                    if (bitmap != null) {
                        binding.idCropView.setCropRect(rect)
                    }
                }
            }
        }
    }

    private fun setIdPreviewBitmap(bitmap: Bitmap?) {
        val oldBitmap = idPreviewBitmap
        idPreviewBitmap = bitmap
        binding.idCropView.setBitmap(bitmap)
        oldBitmap?.recycle()
    }

    private fun releaseIdPreview() {
        idPreviewGeneration++
        setIdPreviewBitmap(null)
    }

    private fun loadSplitPreviewBitmap() {
        // 图片分栏仍要求单张；PDF 加载当前预览页，切分线逐页独立。
        val photo = when {
            selectedPhotos.isEmpty() -> null
            selectedPhotos.first().sourceType == PhotoSourceType.PDF_PAGE ->
                selectedPhotos.getOrNull(previewPageIndex)
            else -> selectedPhotos.singleOrNull()
        } ?: run {
            releasePreviewBitmap()
            return
        }

        val generation = ++previewLoadGeneration
        executor.execute {
            val bitmap = try {
                previewBitmapLoader.load(photo)
            } catch (_: Exception) {
                null
            }

            mainHandler.post {
                if (isDestroyed || isFinishing || generation != previewLoadGeneration) {
                    bitmap?.recycle()
                    return@post
                }
                setPreviewBitmap(bitmap)
                // 翻页时滑杆与红线一起等新预览图就绪后再更新。
                updateSplitSliderValues()
            }
        }
    }

    /**
     * 切换 PDF 预览页。切分线滑杆随之切到该页自己的那一份。
     */
    private fun showPreviewPage(index: Int) {
        val pageCount = selectedPdf?.pageCount ?: return
        if (index !in 0 until pageCount) {
            return
        }

        previewPageIndex = index
        // 先只响应页码和按钮；预览图、红线、滑杆在加载完成后一起更新。
        updatePageNavigation()
        loadSplitPreviewBitmap()
    }

    private fun handleShareIntent(intent: Intent) {
        val uris = shareIntentParser.parse(intent)
        if (uris.isEmpty()) {
            return
        }

        val pdfUris = uris.filter { isPdf(it, intent.type) }
        when {
            pdfUris.isEmpty() -> loadMetadata(uris)
            // 一次只支持一个 PDF，也不支持图片和 PDF 混合。
            uris.size > 1 -> Toast.makeText(
                this,
                R.string.pdf_single_file_only,
                Toast.LENGTH_LONG
            ).show()
            else -> loadPdfMetadata(pdfUris.first())
        }
    }

    private fun isPdf(uri: Uri, intentType: String?): Boolean {
        // 有些 provider 把 PDF 返回成 application/octet-stream，
        // 因此 intent 自带的 MIME 也作为正向信号。
        val type = contentResolver.getType(uri)
        if (type == MIME_PDF || intentType == MIME_PDF) {
            return true
        }
        // MIME 不可靠时按扩展名兜底；SAF 返回 content:// 也适用，
        // 避免云盘来源的 PDF 被误送进图片加载器。
        return uri.lastPathSegment?.endsWith(".pdf", ignoreCase = true) == true
    }

    /**
     * 统一选择入口：照片可多选，PDF 仅单份；混选与多份 PDF 直接拒绝。
     */
    private fun handlePickedDocuments(uris: List<Uri>) {
        val pdfUris = uris.filter { isPdf(it, null) }
        when {
            pdfUris.isEmpty() -> loadMetadata(uris)
            uris.size == 1 -> loadPdfMetadata(pdfUris.first())
            else -> showToast(getString(R.string.pdf_single_file_only))
        }
    }

    /**
     * 底部主按钮按模式分发：打印模式走打印，证件照模式走导出。
     */
    private fun onPrimaryActionClicked() {
        when (taskMode) {
            PrintTaskMode.ID_PHOTO_SHEET -> startIdPhotoExport()
            else -> startPrint(taskMode, layoutMode, fitMode, resolutionMode)
        }
    }

    private fun startIdPhotoExport() {
        val photos = selectedPhotos
        if (photos.isEmpty()) {
            Toast.makeText(this, R.string.select_photos_first, Toast.LENGTH_SHORT).show()
            return
        }
        if (photos.first().sourceType == PhotoSourceType.PDF_PAGE) {
            // PDF 输入会被强制切分栏，正常到不了这里；守卫兜底。
            Toast.makeText(this, R.string.pdf_requires_split_mode, Toast.LENGTH_SHORT).show()
            return
        }
        if (photos.size > 1) {
            Toast.makeText(this, R.string.id_requires_single_photo, Toast.LENGTH_SHORT).show()
            return
        }
        exportLauncher.launch(suggestedExportName())
    }

    private fun suggestedExportName(): String {
        val slug = when (idPhotoSize) {
            IdPhotoSize.ID_1INCH -> "1in"
            IdPhotoSize.ID_2INCH -> "2in"
            IdPhotoSize.ID_2IN_LARGE -> "2inL"
        }
        return when (idOutputMode) {
            IdPhotoOutput.SHEET -> {
                val spec = IdPhotoSheetExporter.sheetSpec(idPhotoSize, config)
                "idphoto_${slug}_${spec.columns}x${spec.rows}.jpg"
            }
            IdPhotoOutput.SINGLE -> "idphoto_${slug}_single.jpg"
        }
    }

    /**
     * 后台合成并写出 JPEG；结果（含低分辨率提示）统一回主线程 Toast。
     */
    private fun runIdPhotoExport(uri: Uri) {
        val photo = selectedPhotos.firstOrNull()
        if (photo == null) {
            if (restoringSource) {
                // 重建后的来源仍在异步恢复：挂起导出，载入完成后自动继续
                //（构图从实例状态恢复，见 restoreSavedState）。
                pendingExport = PendingExport(uri, idPhotoSize, idOutputMode, pendingCropRect)
                showToast(getString(R.string.export_pending))
                return
            }
            executor.execute { abandonCreatedDocument(uri) }
            showToast(getString(R.string.select_photos_first))
            return
        }
        executeExport(photo, uri, idPhotoSize, idOutputMode, binding.idCropView.getCropRect())
    }

    /**
     * 后台合成并写出 JPEG；结果（含低分辨率提示）统一回主线程 Toast。
     */
    private fun executeExport(
        photo: PhotoMetadata,
        uri: Uri,
        size: IdPhotoSize,
        mode: IdPhotoOutput,
        cropRect: RectF?
    ) {
        binding.printButton.isEnabled = false

        executor.execute {
            val result = try {
                val exporter = IdPhotoSheetExporter(contentResolver, config)
                when (mode) {
                    IdPhotoOutput.SHEET -> exporter.exportSheet(photo, size, uri, cropRect)
                    IdPhotoOutput.SINGLE -> exporter.exportSingle(photo, size, uri, cropRect)
                }
            } catch (error: Exception) {
                // 导出失败：放弃本次输出并删除已创建的目标文件，避免残留空/半截文件。
                abandonCreatedDocument(uri)
                mainHandler.post {
                    if (isDestroyed || isFinishing) {
                        return@post
                    }
                    binding.printButton.isEnabled = selectedPhotos.isNotEmpty()
                    showToast(getString(R.string.export_failed, error.message ?: ""))
                }
                return@execute
            }

            mainHandler.post {
                if (isDestroyed || isFinishing) {
                    return@post
                }
                binding.printButton.isEnabled = selectedPhotos.isNotEmpty()
                if (result.lowResolution) {
                    showToast(getString(R.string.id_low_resolution))
                }
                if (mode == IdPhotoOutput.SINGLE) {
                    val kb = (result.fileSizeBytes + 1023) / 1024
                    showToast(getString(R.string.export_success_size, "$kb KB"))
                } else {
                    showToast(getString(R.string.export_success))
                }
            }
        }
    }

    /**
     * 来源恢复完成后的导出请求清算：照片就绪则继续导出，否则放弃并清理空文件。
     */
    private fun resolvePendingExport() {
        val pending = pendingExport ?: return
        pendingExport = null

        val photo = selectedPhotos.firstOrNull()
        if (photo == null || photo.sourceType == PhotoSourceType.PDF_PAGE) {
            // 来源失败，或载入的是 PDF（不支持证件照导出）。
            executor.execute { abandonCreatedDocument(pending.uri) }
            return
        }
        executeExport(photo, pending.uri, pending.size, pending.mode, pending.cropRect)
    }

    private fun showToast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    /**
     * CreateDocument 在用户选中位置时就会创建空文件；
     * 放弃导出或导出失败时删除它，避免残留 0 字节文件。
     */
    private fun abandonCreatedDocument(uri: Uri) {
        try {
            contentResolver.delete(uri, null, null)
        } catch (_: Exception) {
            // 个别 provider 不支持删除；残留的空文件可手动清理。
        }
    }

    private fun loadMetadata(
        uris: List<Uri>
    ) {
        binding.selectedCountText.text = getString(R.string.loading_photos)
        binding.printButton.isEnabled = false
        releasePreviewBitmap()
        releaseIdPreview()
        // 新输入使旧构图失效；重建恢复路径在载入调用之后重新写入。
        pendingCropRect = null

        executor.execute {
            try {
                val metadata = uris.map { uri ->
                    metadataLoader.load(uri)
                }

                mainHandler.post {
                    if (isDestroyed || isFinishing) {
                        return@post
                    }
                    val previousWasPdf = selectedPdf != null
                    selectedPdf = null
                    selectedPhotos = metadata
                    if (previousWasPdf) {
                        // PDF→图片：页数语义变化，切分线回到单页等分。
                        resetSplitPositionsForSelection(pageCount = 1)
                    } else {
                        // 图片之间沿用上一次调整的切分线（保持原有行为）。
                        previewPageIndex = 0
                    }
                    // 载入新图片停留在当前功能模式（v1.0.11 起）；
                    // 只有 PDF 输入才强制切换，见 loadPdfMetadata。
                    binding.selectedCountText.text = getString(
                        R.string.selected_count,
                        selectedPhotos.size
                    )
                    binding.printButton.isEnabled = selectedPhotos.isNotEmpty()
                    updateTaskModeSections()
                    updateSplitLineControls()
                    restoringSource = false
                    resolvePendingExport()
                    refreshPreviewForTaskMode()
                }
            } catch (error: Exception) {
                mainHandler.post {
                    if (isDestroyed || isFinishing) {
                        return@post
                    }
                    selectedPdf = null
                    selectedPhotos = emptyList()
                    resetSplitPositionsForSelection(pageCount = 1)
                    releasePreviewBitmap()
                    releaseIdPreview()
                    binding.selectedCountText.text = getString(
                        R.string.selected_count,
                        0
                    )
                    binding.printButton.isEnabled = false
                    updateTaskModeSections()
                    updateSplitLineControls()
                    restoringSource = false
                    resolvePendingExport()
                    Toast.makeText(
                        this,
                        getString(R.string.read_photo_failed, error.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun loadPdfMetadata(
        uri: Uri,
        previousPageCountHint: Int? = null,
        clearCache: Boolean = true
    ) {
        binding.selectedCountText.text = getString(R.string.loading_pdf)
        binding.printButton.isEnabled = false
        releasePreviewBitmap()
        releaseIdPreview()
        pendingCropRect = null

        executor.execute {
            try {
                // 选择新 PDF 时清理旧副本；不要等到 onWrite 结束再删。
                // 重建恢复路径不清理：resolvedUri 可能就指向当前正在使用的缓存副本。
                if (clearCache) {
                    pdfMetadataLoader.clearCachedPdfs()
                }
                val source = pdfMetadataLoader.load(uri)

                mainHandler.post {
                    if (isDestroyed || isFinishing) {
                        source.cachedFile?.delete()
                        return@post
                    }
                    restoringSource = false
                    // PDF 恢复后进入分栏拆印，挂起的证件照导出已不适用：放弃并清理。
                    pendingExport?.let { pending ->
                        pendingExport = null
                        executor.execute { abandonCreatedDocument(pending.uri) }
                    }
                    val wasPdf = selectedPdf != null
                    val oldPageCount = selectedPdf?.pageCount
                    selectedPdf = source
                    selectedPhotos = source.pages
                    // pdf→pdf 且页数不变时保留逐页切分线；重建恢复按提示页数判断；
                    // 页数变化或图片→PDF 时全部回到等分。
                    val keepLines = if (wasPdf) {
                        oldPageCount == source.pageCount
                    } else {
                        source.pageCount == previousPageCountHint
                    }
                    if (!keepLines) {
                        resetSplitPositionsForSelection(source.pageCount)
                    }
                    // PDF 输入永远强制切分栏拆印（包括从证件照模式载入 PDF 的情况）。
                    val alreadySplit =
                        binding.taskModeGroup.checkedRadioButtonId == R.id.task_split_radio
                    taskMode = PrintTaskMode.COLUMN_SPLIT
                    binding.taskModeGroup.check(R.id.task_split_radio)
                    binding.selectedCountText.text = getString(
                        R.string.selected_pdf_pages,
                        source.pageCount
                    )
                    binding.printButton.isEnabled = true
                    updateTaskModeSections()
                    updateSplitLineControls()
                    if (alreadySplit) {
                        // check() 在已选中时不会触发监听，手动刷新预览。
                        refreshPreviewForTaskMode()
                    }
                }
            } catch (error: Exception) {
                mainHandler.post {
                    if (isDestroyed || isFinishing) {
                        return@post
                    }
                    selectedPdf = null
                    selectedPhotos = emptyList()
                    resetSplitPositionsForSelection(pageCount = 1)
                    releasePreviewBitmap()
                    releaseIdPreview()
                    binding.selectedCountText.text = getString(
                        R.string.selected_count,
                        0
                    )
                    binding.printButton.isEnabled = false
                    updateTaskModeSections()
                    updateSplitLineControls()
                    restoringSource = false
                    resolvePendingExport()
                    Toast.makeText(
                        this,
                        getString(R.string.read_pdf_failed, error.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun startPrint(
        taskMode: PrintTaskMode,
        layoutMode: PrintLayoutMode,
        fitMode: PhotoFitMode,
        resolutionMode: PhotoResolutionMode
    ) {
        if (selectedPhotos.isEmpty()) {
            Toast.makeText(this, R.string.select_photos_first, Toast.LENGTH_SHORT).show()
            return
        }

        val pages = when (taskMode) {
            PrintTaskMode.PHOTO_LAYOUT -> {
                if (selectedPhotos.any { it.sourceType == PhotoSourceType.PDF_PAGE }) {
                    Toast.makeText(
                        this,
                        R.string.pdf_requires_split_mode,
                        Toast.LENGTH_SHORT
                    ).show()
                    return
                }
                layoutPlanner.plan(
                    photos = selectedPhotos,
                    preset = selectedPreset,
                    mode = layoutMode,
                    fitMode = fitMode,
                    resolutionMode = resolutionMode
                )
            }
            PrintTaskMode.ID_PHOTO_SHEET -> {
                // 证件照导出走 onPrimaryActionClicked 分发，不进入打印路径。
                emptyList()
            }
            PrintTaskMode.COLUMN_SPLIT -> {
                val isPdf =
                    selectedPhotos.first().sourceType == PhotoSourceType.PDF_PAGE
                if (isPdf) {
                    if (selectedPhotos.any {
                            it.sourceType != PhotoSourceType.PDF_PAGE
                        }
                    ) {
                        Toast.makeText(
                            this,
                            R.string.pdf_mixed_sources,
                            Toast.LENGTH_SHORT
                        ).show()
                        return
                    }

                    // PDF 每页展开成 N 张 A4：源页 1 的左→右，源页 2 的左→右……
                    // 每页使用自己的切分线。
                    selectedPhotos.flatMapIndexed { index, photo ->
                        val positions = splitPositionsByPage.getOrNull(index)
                            ?: defaultSplitPositions(columnCount)
                        columnSplitLayoutPlanner.plan(
                            photo = photo,
                            columnCount = columnCount,
                            splitPositions = positions.take(columnCount - 1),
                            fitMode = splitFitMode,
                            // PDF 没有「原始像素」概念，固定 300DPI。
                            resolutionMode = PhotoResolutionMode.PRINT_300_DPI
                        )
                    }
                } else {
                    if (selectedPhotos.size != 1) {
                        Toast.makeText(
                            this,
                            R.string.split_requires_single_photo,
                            Toast.LENGTH_SHORT
                        ).show()
                        return
                    }

                    columnSplitLayoutPlanner.plan(
                        photo = selectedPhotos.first(),
                        columnCount = columnCount,
                        splitPositions = (splitPositionsByPage.firstOrNull()
                            ?: defaultSplitPositions(columnCount)).take(columnCount - 1),
                        fitMode = splitFitMode,
                        resolutionMode = resolutionMode
                    )
                }
            }
        }

        printJobSubmitter.submit(pages)
    }

    companion object {
        private const val MIME_IMAGE = "image/*"
        private const val MIME_PDF = "application/pdf"

        private const val STATE_SOURCE_URIS = "state_source_uris"
        private const val STATE_SOURCE_IS_PDF = "state_source_is_pdf"
        private const val STATE_SOURCE_PAGE_COUNT = "state_source_page_count"
        private const val STATE_TASK_MODE = "state_task_mode"
        private const val STATE_PRESET = "state_preset"
        private const val STATE_LAYOUT_MODE = "state_layout_mode"
        private const val STATE_FIT_MODE = "state_fit_mode"
        private const val STATE_RESOLUTION_MODE = "state_resolution_mode"
        private const val STATE_COLUMN_COUNT = "state_column_count"
        private const val STATE_SPLIT_FIT_MODE = "state_split_fit_mode"
        private const val STATE_PREVIEW_PAGE = "state_preview_page"
        private const val STATE_ID_SIZE = "state_id_size"
        private const val STATE_ID_OUTPUT = "state_id_output"
        private const val STATE_SPLIT_PAGE_COUNT = "state_split_page_count"
        private const val STATE_SPLIT_POSITIONS = "state_split_positions"
        private const val STATE_CROP_RECT = "state_crop_rect"
        private const val STATE_PENDING_URI = "state_pending_uri"
        private const val STATE_PENDING_SIZE = "state_pending_size"
        private const val STATE_PENDING_MODE = "state_pending_mode"
    }
}
