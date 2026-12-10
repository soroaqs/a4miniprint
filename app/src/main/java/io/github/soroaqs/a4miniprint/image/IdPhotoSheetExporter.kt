package io.github.soroaqs.a4miniprint.image

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import io.github.soroaqs.a4miniprint.config.PrintConfig
import io.github.soroaqs.a4miniprint.data.IdPhotoSize
import io.github.soroaqs.a4miniprint.data.PhotoMetadata
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.roundToInt

/**
 * 证件照拼版与电子版导出。
 *
 * 输出均为基线 JPEG（Android 平台编码器不产生 progressive），sRGB，
 * 兼容 Canon SELPHY 等 U 盘直读的热升华打印机（要求基线编码、无边距、
 * 纸张设置 100×148）。
 *
 * 构图：v1.0.11 首版为整图居中裁切（COVER）；[extractBare] 的 cropRect 参数预留给
 * 后续的取景框构图，传入归一化区域后即替换居中裁切。
 */
class IdPhotoSheetExporter(
    private val contentResolver: ContentResolver,
    private val config: PrintConfig
) {

    /** 导出结果。[lowResolution] 表示裁切区域像素低于目标像素，成品可能偏软。 */
    data class Result(
        val lowResolution: Boolean,
        val fileSizeBytes: Long
    )

    /**
     * 明信片相纸（Hagaki 规格）拼版。tile = round(mm×dpi/25.4)，裸照 = tile − 2×白边，
     * 网格 = 画布内可容纳的行列数，余量留在右/下（与 PS 图案填充一致）。
     */
    data class SheetSpec(
        val canvasWidthPx: Int,
        val canvasHeightPx: Int,
        val tileWidthPx: Int,
        val tileHeightPx: Int,
        val bareWidthPx: Int,
        val bareHeightPx: Int,
        val columns: Int,
        val rows: Int
    )

    fun exportSheet(
        photo: PhotoMetadata,
        size: IdPhotoSize,
        output: Uri,
        cropRect: RectF? = null
    ): Result {
        val spec = sheetSpec(size, config)
        val borderPx = mmToPx(config.idPhotoBorderMm, config.targetDpi)
        val (bare, lowResolution) = extractBare(
            photo = photo,
            targetWidthPx = spec.bareWidthPx,
            targetHeightPx = spec.bareHeightPx,
            cropRect = cropRect
        )

        // 拼版画布即相纸底色，先铺白；网格整体居中，余量对半分布在四周，
        // 最大程度规避真实打印机的边缘裁切（2026-12-08 由左上角锚点调整为居中）。
        val sheet = Bitmap.createBitmap(
            spec.canvasWidthPx,
            spec.canvasHeightPx,
            Bitmap.Config.ARGB_8888
        )
        sheet.eraseColor(Color.WHITE)
        val paint = Paint().apply {
            isAntiAlias = true
            isFilterBitmap = true
        }
        val canvas = Canvas(sheet)
        val destination = RectF()
        val offsetX = (spec.canvasWidthPx - spec.columns * spec.tileWidthPx) / 2
        val offsetY = (spec.canvasHeightPx - spec.rows * spec.tileHeightPx) / 2
        try {
            for (row in 0 until spec.rows) {
                for (column in 0 until spec.columns) {
                    destination.set(
                        (offsetX + column * spec.tileWidthPx + borderPx).toFloat(),
                        (offsetY + row * spec.tileHeightPx + borderPx).toFloat(),
                        (offsetX + column * spec.tileWidthPx + borderPx + spec.bareWidthPx).toFloat(),
                        (offsetY + row * spec.tileHeightPx + borderPx + spec.bareHeightPx).toFloat()
                    )
                    canvas.drawBitmap(bare, null, destination, paint)
                }
            }

            contentResolver.openOutputStream(output)?.use { stream ->
                if (!sheet.compress(
                        Bitmap.CompressFormat.JPEG,
                        config.idPhotoSheetQuality,
                        stream
                    )
                ) {
                    throw IOException("JPEG 编码失败")
                }
            } ?: throw IOException("无法打开输出位置")
        } finally {
            sheet.recycle()
            bare.recycle()
        }
        return Result(lowResolution = lowResolution, fileSizeBytes = 0)
    }

    fun exportSingle(
        photo: PhotoMetadata,
        size: IdPhotoSize,
        output: Uri,
        cropRect: RectF? = null
    ): Result {
        val pixels = singlePixels(size, config)
        val (bare, lowResolution) = extractBare(
            photo = photo,
            targetWidthPx = pixels.first,
            targetHeightPx = pixels.second,
            cropRect = cropRect
        )

        try {
            // 体积保险丝：超 200KB 时逐档降质量重压，到下限为止仍超出则按最低质量写出。
            var quality = config.idPhotoSingleQualityStart
            var data: ByteArray
            while (true) {
                val buffer = ByteArrayOutputStream()
                if (!bare.compress(Bitmap.CompressFormat.JPEG, quality, buffer)) {
                    throw IOException("JPEG 编码失败")
                }
                data = buffer.toByteArray()
                if (data.size <= config.idPhotoSingleMaxBytes ||
                    quality <= config.idPhotoSingleQualityFloor
                ) {
                    break
                }
                quality -= 10
            }

            contentResolver.openOutputStream(output)?.use { stream ->
                stream.write(data)
            } ?: throw IOException("无法打开输出位置")
            return Result(lowResolution = lowResolution, fileSizeBytes = data.size.toLong())
        } finally {
            bare.recycle()
        }
    }

    /**
     * 解码源图、修正 EXIF、裁出目标宽高比并缩放到目标像素。
     *
     * [cropRect] 为 null 时按整图居中裁切（COVER）；
     * 非 null 时使用归一化区域（0..1，基于修正 EXIF 后的坐标）。
     */
    private fun extractBare(
        photo: PhotoMetadata,
        targetWidthPx: Int,
        targetHeightPx: Int,
        cropRect: RectF?
    ): Pair<Bitmap, Boolean> {
        // 按裁切区域实际像素算采样率，避免几千×几千的原图整张进内存。
        val cropWidthPx = (photo.orientedWidth * (cropRect?.width() ?: 1f)).roundToInt()
        val cropHeightPx = (photo.orientedHeight * (cropRect?.height() ?: 1f)).roundToInt()
        val sampleSize = calculateSampleSize(
            cropWidthPx,
            cropHeightPx,
            targetWidthPx,
            targetHeightPx
        )
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val decoded = contentResolver.openInputStream(photo.uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, options)
        } ?: error("无法读取图片：${photo.uri}")

        val oriented = applyOrientation(decoded, photo.exifOrientation)
        if (oriented !== decoded) {
            decoded.recycle()
        }

        val cropped: Bitmap = if (cropRect != null) {
            cropToNormalizedRect(oriented, cropRect)
        } else {
            cropToCover(oriented, targetWidthPx, targetHeightPx)
        }
        if (cropped !== oriented) {
            oriented.recycle()
        }

        val lowResolution =
            cropped.width < targetWidthPx || cropped.height < targetHeightPx

        val scaled = Bitmap.createScaledBitmap(cropped, targetWidthPx, targetHeightPx, true)
        if (scaled !== cropped) {
            cropped.recycle()
        }
        return scaled to lowResolution
    }

    /** 居中裁切到目标宽高比（COVER）。 */
    private fun cropToCover(bitmap: Bitmap, targetWidthPx: Int, targetHeightPx: Int): Bitmap {
        val sourceAspect = bitmap.width.toFloat() / bitmap.height
        val targetAspect = targetWidthPx.toFloat() / targetHeightPx

        val left: Int
        val top: Int
        val width: Int
        val height: Int
        if (sourceAspect > targetAspect) {
            width = (bitmap.height * targetAspect).roundToInt().coerceIn(1, bitmap.width)
            height = bitmap.height
            left = (bitmap.width - width) / 2
            top = 0
        } else {
            width = bitmap.width
            height = (bitmap.width / targetAspect).roundToInt().coerceIn(1, bitmap.height)
            left = 0
            top = (bitmap.height - height) / 2
        }
        return Bitmap.createBitmap(bitmap, left, top, width, height)
    }

    /** 按归一化区域裁切（0..1），预留给取景框构图。 */
    private fun cropToNormalizedRect(bitmap: Bitmap, rect: RectF): Bitmap {
        val left = (bitmap.width * rect.left).roundToInt().coerceIn(0, bitmap.width - 1)
        val top = (bitmap.height * rect.top).roundToInt().coerceIn(0, bitmap.height - 1)
        val right = (bitmap.width * rect.right).roundToInt().coerceIn(left + 1, bitmap.width)
        val bottom = (bitmap.height * rect.bottom).roundToInt().coerceIn(top + 1, bitmap.height)
        return Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
    }

    private fun calculateSampleSize(
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Int {
        var sampleSize = 1
        while (
            sourceWidth / (sampleSize * 2) >= targetWidth &&
            sourceHeight / (sampleSize * 2) >= targetHeight
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()

        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }

        return Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            matrix,
            true
        )
    }

    companion object {
        private fun mmToPx(valueMm: Float, dpi: Int): Int {
            return (valueMm / 25.4f * dpi).roundToInt()
        }

        /** 拼版规格（含网格自动计算）。UI 说明行与导出共用，保证口径一致。 */
        fun sheetSpec(size: IdPhotoSize, config: PrintConfig): SheetSpec {
            val borderPx = mmToPx(config.idPhotoBorderMm, config.targetDpi)
            val tileWidthPx = mmToPx(size.bareWidthMm + 2 * config.idPhotoBorderMm, config.targetDpi)
            val tileHeightPx = mmToPx(size.bareHeightMm + 2 * config.idPhotoBorderMm, config.targetDpi)
            val canvasWidthPx = mmToPx(config.hagakiWidthMm, config.targetDpi)
            val canvasHeightPx = mmToPx(config.hagakiHeightMm, config.targetDpi)

            return SheetSpec(
                canvasWidthPx = canvasWidthPx,
                canvasHeightPx = canvasHeightPx,
                tileWidthPx = tileWidthPx,
                tileHeightPx = tileHeightPx,
                bareWidthPx = tileWidthPx - 2 * borderPx,
                bareHeightPx = tileHeightPx - 2 * borderPx,
                columns = canvasWidthPx / tileWidthPx,
                rows = canvasHeightPx / tileHeightPx
            )
        }

        /** 电子版像素：对裸照 mm 直接取整（295×413 / 413×579 / 390×567）。 */
        fun singlePixels(size: IdPhotoSize, config: PrintConfig): Pair<Int, Int> {
            return mmToPx(size.bareWidthMm, config.targetDpi) to
                mmToPx(size.bareHeightMm, config.targetDpi)
        }
    }
}
