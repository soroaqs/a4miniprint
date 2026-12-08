package io.github.soroaqs.a4miniprint.layout

import android.graphics.RectF
import io.github.soroaqs.a4miniprint.config.PrintConfig
import io.github.soroaqs.a4miniprint.config.PrintPreset
import io.github.soroaqs.a4miniprint.data.PhotoFitMode
import io.github.soroaqs.a4miniprint.data.PhotoMetadata
import io.github.soroaqs.a4miniprint.data.PhotoResolutionMode
import io.github.soroaqs.a4miniprint.data.PhotoSlot
import io.github.soroaqs.a4miniprint.data.PrintLayoutMode
import io.github.soroaqs.a4miniprint.data.PrintPage

/**
 * 统一使用 A4 竖版页面计算照片落位。
 *
 * 单张尺寸和网格来自所选 [PrintPreset]，混合横竖照片时按同一网格排，
 * 横版照片由 PhotoDecoder 自动旋转成竖版后再填入格子。
 */
class PrintLayoutPlanner(private val config: PrintConfig) {

    fun plan(
        photos: List<PhotoMetadata>,
        preset: PrintPreset,
        mode: PrintLayoutMode,
        fitMode: PhotoFitMode,
        resolutionMode: PhotoResolutionMode
    ): List<PrintPage> {
        if (photos.isEmpty()) {
            return emptyList()
        }

        return when (mode) {
            PrintLayoutMode.A4_GRID ->
                planGridPages(photos, preset, fitMode, resolutionMode)
            PrintLayoutMode.SINGLE_PER_PAGE ->
                planSinglePages(photos, preset, fitMode, resolutionMode)
        }
    }

    private fun planGridPages(
        photos: List<PhotoMetadata>,
        preset: PrintPreset,
        fitMode: PhotoFitMode,
        resolutionMode: PhotoResolutionMode
    ): List<PrintPage> {
        return photos
            .chunked(preset.gridColumns * preset.gridRows)
            .map { chunk ->
                buildGridPage(chunk, preset, fitMode, resolutionMode)
            }
    }

    private fun planSinglePages(
        photos: List<PhotoMetadata>,
        preset: PrintPreset,
        fitMode: PhotoFitMode,
        resolutionMode: PhotoResolutionMode
    ): List<PrintPage> {
        return photos.map { photo ->
            PrintPage(
                isPortrait = true,
                slots = listOf(
                    buildSlot(
                        photo = photo,
                        preset = preset,
                        rowIndex = 0,
                        columnIndex = 0,
                        fitMode = fitMode,
                        resolutionMode = resolutionMode
                    )
                )
            )
        }
    }

    private fun buildGridPage(
        photos: List<PhotoMetadata>,
        preset: PrintPreset,
        fitMode: PhotoFitMode,
        resolutionMode: PhotoResolutionMode
    ): PrintPage {
        val slots = photos.mapIndexed { index, photo ->
            buildSlot(
                photo = photo,
                preset = preset,
                rowIndex = index / preset.gridColumns,
                columnIndex = index % preset.gridColumns,
                fitMode = fitMode,
                resolutionMode = resolutionMode
            )
        }

        return PrintPage(
            isPortrait = true,
            slots = slots
        )
    }

    private fun buildSlot(
        photo: PhotoMetadata,
        preset: PrintPreset,
        rowIndex: Int,
        columnIndex: Int,
        fitMode: PhotoFitMode,
        resolutionMode: PhotoResolutionMode
    ): PhotoSlot {
        val slotSize = preset.portraitSlot
        // 两侧和中间的空隙都要参与分配；否则右列会贴到页面边缘，整体视觉偏右。
        val horizontalGapMm =
            (config.pageWidthMm - slotSize.widthMm * preset.gridColumns) /
                (preset.gridColumns + 1)
        val verticalGapMm =
            (config.pageHeightMm - slotSize.heightMm * preset.gridRows) /
                (preset.gridRows + 1)

        val leftMm =
            horizontalGapMm + columnIndex * (slotSize.widthMm + horizontalGapMm) +
                config.horizontalPrintCalibrationMm
        val topMm =
            verticalGapMm + rowIndex * (slotSize.heightMm + verticalGapMm)

        return PhotoSlot(
            photo = photo,
            rectMm = RectF(
                leftMm,
                topMm,
                leftMm + slotSize.widthMm,
                topMm + slotSize.heightMm
            ),
            isPortrait = true,
            fitMode = fitMode,
            resolutionMode = resolutionMode
        )
    }
}
