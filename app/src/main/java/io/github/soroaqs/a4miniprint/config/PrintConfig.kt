package io.github.soroaqs.a4miniprint.config

import androidx.annotation.StringRes
import io.github.soroaqs.a4miniprint.R
import io.github.soroaqs.a4miniprint.data.IdPhotoSize
import io.github.soroaqs.a4miniprint.data.PhotoFitMode
import io.github.soroaqs.a4miniprint.data.PhotoResolutionMode
import io.github.soroaqs.a4miniprint.data.PrintLayoutMode
import io.github.soroaqs.a4miniprint.data.PrintTaskMode
import io.github.soroaqs.a4miniprint.data.SizeMm

/**
 * 输出规格的可配置入口。
 *
 * 页面固定 A4；照片尺寸与网格由 [PrintPreset] 决定，
 * 新增尺寸时只需扩展 [PrintPreset]（下拉列表自动生成）。
 */
data class PrintConfig(
    val defaultPreset: PrintPreset = PrintPreset.NEAR_4X6_ON_A4,
    val pageWidthMm: Float = 210f,
    val pageHeightMm: Float = 297f,
    val targetDpi: Int = 300,
    val defaultLayoutMode: PrintLayoutMode = PrintLayoutMode.A4_GRID,
    val defaultTaskMode: PrintTaskMode = PrintTaskMode.PHOTO_LAYOUT,
    val defaultColumnCount: Int = 3,
    val defaultFitMode: PhotoFitMode = PhotoFitMode.CONTAIN,
    val defaultResolutionMode: PhotoResolutionMode = PhotoResolutionMode.PRINT_300_DPI,
    /**
     * 分栏预览只用于观察切分线，使用远小于打印输出的小图，
     * 限制最长边可避免大图在 UI 预览阶段占用过多内存。
     */
    val previewMaxEdgePx: Int = 1024,
    /**
     * 实测 HP 打印机输出整体略偏右约 1mm；左移 0.5mm 可让左右留白恢复对称。
     */
    val horizontalPrintCalibrationMm: Float = -0.5f,
    /**
     * 证件照拼版：明信片相纸（Hagaki 规格）100×148mm @300dpi，每格带 [idPhotoBorderMm] 白边。
     */
    val hagakiWidthMm: Float = 100f,
    val hagakiHeightMm: Float = 148f,
    val idPhotoBorderMm: Float = 2f,
    val defaultIdPhotoSize: IdPhotoSize = IdPhotoSize.ID_1INCH,
    val idPhotoSheetQuality: Int = 97,
    /**
     * 电子版导出的体积保险丝：quality 从 [idPhotoSingleQualityStart] 逐步降到
     * [idPhotoSingleQualityFloor]，仍超 [idPhotoSingleMaxBytes] 则按最低质量写出。
     */
    val idPhotoSingleMaxBytes: Int = 200 * 1024,
    val idPhotoSingleQualityStart: Int = 97,
    val idPhotoSingleQualityFloor: Int = 50,
    val printJobName: String = "a4miniprint"
) {
    fun pageSize(isPortrait: Boolean): SizeMm {
        return if (isPortrait) {
            SizeMm(widthMm = pageWidthMm, heightMm = pageHeightMm)
        } else {
            SizeMm(widthMm = pageHeightMm, heightMm = pageWidthMm)
        }
    }
}

/**
 * 照片尺寸预设。
 *
 * 每个预设自带网格，避免未来大尺寸套用固定 2×2 时出现负边距。
 * [labelRes] 用于 UI 下拉列表文案。
 *
 * [EXACT_3_5X5_ON_A4] 用 3.5 英寸精确值 88.9mm，UI 显示取整后的 89×127mm；
 * [NEAR_4X6_ON_A4] 是保持 2:3 比例后能放入 A4 四宫格的物理尺寸，不是严格 4×6。
 */
enum class PrintPreset(
    @StringRes val labelRes: Int,
    val portraitSlot: SizeMm,
    val landscapeSlot: SizeMm,
    val gridColumns: Int,
    val gridRows: Int
) {
    EXACT_3_5X5_ON_A4(
        labelRes = R.string.preset_3_5x5,
        portraitSlot = SizeMm(widthMm = 88.9f, heightMm = 127f),
        landscapeSlot = SizeMm(widthMm = 127f, heightMm = 88.9f),
        gridColumns = 2,
        gridRows = 2
    ),
    NEAR_4X6_ON_A4(
        labelRes = R.string.preset_4x6_near,
        portraitSlot = SizeMm(widthMm = 99f, heightMm = 148.5f),
        landscapeSlot = SizeMm(widthMm = 148.5f, heightMm = 99f),
        gridColumns = 2,
        gridRows = 2
    )
}
