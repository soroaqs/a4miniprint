package io.github.soroaqs.a4miniprint.data

import android.graphics.RectF
import android.net.Uri
import androidx.annotation.StringRes
import io.github.soroaqs.a4miniprint.R

data class SizeMm(
    val widthMm: Float,
    val heightMm: Float
)

enum class PrintLayoutMode {
    A4_GRID,
    SINGLE_PER_PAGE
}

/**
 * 顶层任务模式。
 *
 * [PHOTO_LAYOUT] 把照片按所选尺寸排版到 A4；
 * [COLUMN_SPLIT] 用于把一张横向多栏图或 PDF 拆成多张 A4 竖版页面；
 * [ID_PHOTO_SHEET] 把证件照拼版并导出为 JPEG（不走打印链路）。
 */
enum class PrintTaskMode {
    PHOTO_LAYOUT,
    COLUMN_SPLIT,
    ID_PHOTO_SHEET
}

/**
 * 证件照尺寸。裸照像素按 mm 与 300dpi 现算，
 * 拼版用 tile 规则（tile − 2×白边），电子版直接取整，见 IdPhotoSheetExporter。
 */
enum class IdPhotoSize(
    @StringRes val labelRes: Int,
    val bareWidthMm: Float,
    val bareHeightMm: Float
) {
    ID_1INCH(R.string.id_size_1in, 25f, 35f),
    ID_2INCH(R.string.id_size_2in, 35f, 49f),
    ID_2IN_LARGE(R.string.id_size_2in_large, 33f, 48f)
}

/**
 * 证件照导出形态：[SINGLE] 单张电子版（无白边，报名系统上传）；
 * [SHEET] 明信片相纸（Hagaki 规格）100×148 拼版打印版。
 */
enum class IdPhotoOutput {
    SINGLE,
    SHEET
}

enum class PhotoFitMode {
    CONTAIN,
    COVER,
    FILL
}

enum class PhotoResolutionMode {
    PRINT_300_DPI,
    ORIGINAL
}

/**
 * 输入来源类型。
 *
 * [IMAGE] 走 BitmapFactory 解码；[PDF_PAGE] 走 PdfRenderer 栅格化。
 */
enum class PhotoSourceType {
    IMAGE,
    PDF_PAGE
}

/**
 * 照片元数据只保留排版和裁切需要的信息，避免保存完整 Bitmap。
 *
 * PDF 页的 [rawWidth]、[rawHeight] 是 point（1/72 英寸），
 * 与图片的像素尺寸一样只用于计算宽高比和目标尺寸。
 */
data class PhotoMetadata(
    val uri: Uri,
    val rawWidth: Int,
    val rawHeight: Int,
    val exifOrientation: Int,
    val sourceType: PhotoSourceType = PhotoSourceType.IMAGE,
    val pdfPageIndex: Int = 0
) {
    val orientedWidth: Int
        get() = if (exifOrientation in 5..8) rawHeight else rawWidth

    val orientedHeight: Int
        get() = if (exifOrientation in 5..8) rawWidth else rawHeight
}

/**
 * 单个照片在页面上的落位。
 *
 * [rectMm] 使用毫米坐标，打印适配器再统一换算成 PDF point。
 */
data class PhotoSlot(
    val photo: PhotoMetadata,
    val rectMm: RectF,
    val isPortrait: Boolean,
    val fitMode: PhotoFitMode,
    val resolutionMode: PhotoResolutionMode,
    /**
     * 可选的源图裁剪区域，坐标使用 0f..1f 的归一化比例。
     *
     * 分栏拆印会把一张原图切成多栏，每栏生成一张 A4 页面。
     */
    val sourceCropRect: RectF? = null
)

data class PrintPage(
    val isPortrait: Boolean,
    val slots: List<PhotoSlot>
)
