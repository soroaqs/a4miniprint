package io.github.soroaqs.a4miniprint.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import io.github.soroaqs.a4miniprint.BuildConfig
import io.github.soroaqs.a4miniprint.R
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 证件照取景构图控件。
 *
 * 固定取景框（宽高比随证件照尺寸），照片在框内拖动、双指缩放；
 * clamp 保证取景框始终被照片完全覆盖（不露白）。
 * 对外暴露取景框对应的归一化裁切区域（基于修正 EXIF 后的源图坐标，
 * 与降采样预览图的归一化坐标一致）。
 */
class IdPhotoCropView(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var previewBitmap: Bitmap? = null
    private val imageMatrix = Matrix()
    private val frameRect = RectF()
    private var frameAspect = 0f
    private var matrixInitialized = false
    private var minScale = 1f
    private var maxScale = 1f
    private var gestureActive = false
    // 单指拖动的起手位置：框内 = 平移照片，框外（照片或背景）= 滚动整页。
    private var dragStartedInsideFrame = false
    // 框外滚动的基准：用屏幕绝对坐标（rawY）计算增量——页面滚动会移动
    // 本 View，View 内坐标随之漂移，用它算增量会产生反馈抖动。
    private var lastRawY = Float.NaN
    // 双指捏合：自行跟踪两指间距比例，不使用 ScaleGestureDetector。
    // 框架实现带「开始阈值（spanSlop = touchSlop × 2）」且指针数量变化会重置
    // 缩放基准——缩小手势（向中心收敛）的尾段会被吃掉，导致分段缩放
    // 无法回到初始大小。自算比例无任何阈值，放大与缩小严格互逆。
    private var pinchActive = false
    private var lastSpan = 0f
    private val matrixValues = FloatArray(9)

    private val bitmapPaint = Paint().apply {
        isAntiAlias = true
        isFilterBitmap = true
    }
    private val dimPaint = Paint().apply {
        color = Color.argb(120, 0, 0, 0)
    }
    private val framePaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
    }
    private val placeholderPaint = Paint().apply {
        color = Color.argb(160, 107, 114, 128)
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            14f,
            resources.displayMetrics
        )
        textAlign = Paint.Align.CENTER
    }
    private val placeholderText = context.getString(R.string.id_crop_placeholder)

    // 仅 debug 构建可见的事件流诊断（定位双指手势失效问题，修复后移除）。
    private val debugBackingPaint = Paint().apply {
        color = Color.argb(215, 17, 24, 39)
    }
    private val debugPaint = Paint().apply {
        color = Color.argb(255, 252, 105, 105)
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            11f,
            resources.displayMetrics
        )
    }
    private var lastDebugText = ""

    private val scrollListener = object : GestureDetector.SimpleOnGestureListener() {
        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float
        ): Boolean {
            // 多指移动（含捏合起始的焦点跳变脉冲）交给双指缩放处理，不平移。
            if (previewBitmap == null || e2.pointerCount > 1 || pinchActive) {
                return true
            }
            if (dragStartedInsideFrame) {
                // 框内单指：平移照片。
                imageMatrix.postTranslate(-distanceX, -distanceY)
                clampTranslation()
                invalidate()
            } else {
                // 框外单指（照片或背景）：滚动整页。
                onPageScrollBy?.invoke(distanceY.roundToInt())
            }
            return true
        }
    }

    private val gestureDetector = GestureDetector(context, scrollListener)

    /**
     * 框外单指拖动时的整页滚动回调（由 MainActivity 驱动父 ScrollView）。
     */
    var onPageScrollBy: ((Int) -> Unit)? = null

    /**
     * 设置预览图并重置为居中 COVER 构图。bitmap 由调用方持有与回收。
     */
    fun setBitmap(bitmap: Bitmap?) {
        previewBitmap = bitmap
        matrixInitialized = false
        layoutFrame()
        invalidate()
    }

    /**
     * 更新取景框宽高比。比例不变时保留当前构图
     * （1寸与2寸同为 5:7，切换不重置）；比例变化时重置为居中 COVER。
     */
    fun setFrameAspect(aspect: Float) {
        if (frameAspect != aspect) {
            frameAspect = aspect
            matrixInitialized = false
            layoutFrame()
            invalidate()
        }
    }

    /**
     * 按归一化裁切区域恢复构图：把源图上 rect 对应的区域精确映射到取景框。
     * 用于旋转 / 分屏等配置变更后的构图恢复；须在预览图加载完成后调用。
     */
    fun setCropRect(rect: RectF) {
        val bitmap = previewBitmap ?: return
        val srcWidth = rect.width() * bitmap.width
        val srcHeight = rect.height() * bitmap.height
        if (frameRect.isEmpty || srcWidth <= 0f || srcHeight <= 0f) {
            return
        }

        val srcLeft = rect.left * bitmap.width
        val srcTop = rect.top * bitmap.height
        // 裁切区域比例与取景框一致（用户按框取景），取较大缩放即可精确覆盖。
        val scale = max(
            frameRect.width() / srcWidth,
            frameRect.height() / srcHeight
        )
        imageMatrix.reset()
        imageMatrix.setScale(scale, scale)
        imageMatrix.postTranslate(
            frameRect.centerX() - (srcLeft * scale + srcWidth * scale / 2f),
            frameRect.centerY() - (srcTop * scale + srcHeight * scale / 2f)
        )
        minScale = max(
            frameRect.width() / bitmap.width,
            frameRect.height() / bitmap.height
        )
        maxScale = minScale * 4f
        matrixInitialized = true
        clampTranslation()
        invalidate()
    }

    /**
     * 取景框对应的归一化裁切区域（0..1）。
     * 无预览图时返回 null，导出回退为整图居中裁切。
     */
    fun getCropRect(): RectF? {
        val bitmap = previewBitmap ?: return null
        val inverse = Matrix()
        if (!imageMatrix.invert(inverse)) {
            return null
        }
        val crop = RectF()
        inverse.mapRect(crop, frameRect)
        val rect = RectF(
            (crop.left / bitmap.width).coerceIn(0f, 1f),
            (crop.top / bitmap.height).coerceIn(0f, 1f),
            (crop.right / bitmap.width).coerceIn(0f, 1f),
            (crop.bottom / bitmap.height).coerceIn(0f, 1f)
        )
        if (rect.width() <= 0f || rect.height() <= 0f) {
            return null
        }
        return rect
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutFrame()
        // 视图尺寸变化（分屏 / 多窗口）后按新取景框重新钳制，
        // 避免照片不再覆盖取景框导致导出区域与所见不符。
        if (matrixInitialized) {
            refitToFrame()
        }
        invalidate()
    }

    /** 视图尺寸变化后，把当前缩放钳回新取景框的覆盖范围并修正平移。 */
    private fun refitToFrame() {
        val bitmap = previewBitmap ?: return
        imageMatrix.getValues(matrixValues)
        val cover = max(
            frameRect.width() / bitmap.width,
            frameRect.height() / bitmap.height
        )
        minScale = cover
        maxScale = cover * 4f
        val current = matrixValues[Matrix.MSCALE_X]
        if (current < minScale || current > maxScale) {
            val factor = current.coerceIn(minScale, maxScale) / current
            imageMatrix.postScale(factor, factor, frameRect.centerX(), frameRect.centerY())
        }
        clampTranslation()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (BuildConfig.DEBUG) {
            val span = if (event.pointerCount >= 2) pointerSpan(event) else 0f
            imageMatrix.getValues(matrixValues)
            lastDebugText =
                "a=${event.actionMasked} pc=${event.pointerCount} act=$gestureActive " +
                    "pinch=$pinchActive span=${span.roundToInt()} s=" +
                    "${matrixValues[Matrix.MSCALE_X]}"
            Log.d("IdPhotoCrop", lastDebugText)
            invalidate()
        }
        // 整个预览区接管手势（有照片时），按起手位置路由行为：
        //   双指（任意位置起手，含框外照片上）= 缩放——缩小的起手指距较宽，
        //     高倍率下宽起手会落在框外的照片上，必须全区域接管才能响应；
        //   单指框内 = 平移照片（照片在固定框下移动，构图随之调整）；
        //   单指框外（照片或背景）= 整页滚动（手动驱动父 ScrollView）。
        // 接管后统一 requestDisallowInterceptTouchEvent，避免父级中途拦截竞态。
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureActive = previewBitmap != null
                dragStartedInsideFrame = frameRect.contains(event.x, event.y)
                lastRawY = event.rawY
                parent?.requestDisallowInterceptTouchEvent(gestureActive)
                pinchActive = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二根手指落下：进入捏合，以当前指间距为缩放基准。
                if (gestureActive && event.pointerCount >= 2) {
                    pinchActive = true
                    lastSpan = pointerSpan(event)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // 指数不足两根：退出捏合，剩余单指回到平移 / 滚动。
                if (event.pointerCount - 1 < 2) {
                    pinchActive = false
                    // 捏合期间指位变化，重置滚动基准避免首帧跳动。
                    lastRawY = Float.NaN
                } else {
                    // 仍≥2 指（如三指抬起一根）：存活指针会重排（span 突变），
                    // 基准指距在下一个 MOVE 重测（NaN 触发），避免缩放突跳。
                    lastSpan = Float.NaN
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (gestureActive) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                pinchActive = false
            }
        }

        if (!gestureActive) {
            return super.onTouchEvent(event)
        }

        if (pinchActive && event.actionMasked == MotionEvent.ACTION_MOVE) {
            // 捏合缩放：比例 = 当前指间距 / 上一次指间距，锚点为两指当前中点。
            // 自算比例无任何阈值：放大与缩小的指距位移严格互逆（往返恒等于 1）。
            // 事件仍交给 GestureDetector 以维护其内部指针状态，
            // 但 onScroll 已按多指门控，不会叠加平移。
            val span = pointerSpan(event)
            if (lastSpan > 0f && span > 0f) {
                imageMatrix.getValues(matrixValues)
                val current = matrixValues[Matrix.MSCALE_X]
                val target = (current * (span / lastSpan)).coerceIn(minScale, maxScale)
                val factor = target / current
                if (factor != 1f) {
                    imageMatrix.postScale(
                        factor,
                        factor,
                        (event.getX(0) + event.getX(1)) / 2f,
                        (event.getY(0) + event.getY(1)) / 2f
                    )
                    clampTranslation()
                    invalidate()
                }
            }
            lastSpan = span
            return true
        }

        if (!dragStartedInsideFrame && event.actionMasked == MotionEvent.ACTION_MOVE) {
            // 框外单指：按屏幕坐标增量滚动整页（rawY 不受页面滚动影响，无反馈抖动）。
            if (lastRawY.isNaN()) {
                lastRawY = event.rawY
            } else {
                onPageScrollBy?.invoke((lastRawY - event.rawY).roundToInt())
                lastRawY = event.rawY
            }
            return true
        }

        val handled = gestureDetector.onTouchEvent(event)
        // 框内起手必须消费 ACTION_DOWN：诊断实测 GestureDetector 对 DOWN 的
        // 返回值在此场景下为 false（此时 handled||super = false），整个手势流
        // 会从第一根手指起让给父级，表现为框内手势完全失效、只滚页面。
        // 消费 DOWN 后，后续 MOVE / POINTER_DOWN / UP 都会跟随本 View。
        val result = if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            true
        } else {
            handled || super.onTouchEvent(event)
        }
        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            gestureActive = false
        }
        return result
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bitmap = previewBitmap
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            canvas.drawText(
                placeholderText,
                width / 2f,
                (height + placeholderPaint.textSize) / 2f,
                placeholderPaint
            )
            drawDebugOverlay(canvas)
            return
        }

        canvas.drawBitmap(bitmap, imageMatrix, null)
        // 取景框外压暗。
        canvas.drawRect(0f, 0f, width.toFloat(), frameRect.top, dimPaint)
        canvas.drawRect(0f, frameRect.bottom, width.toFloat(), height.toFloat(), dimPaint)
        canvas.drawRect(0f, frameRect.top, frameRect.left, frameRect.bottom, dimPaint)
        canvas.drawRect(frameRect.right, frameRect.top, width.toFloat(), frameRect.bottom, dimPaint)
        canvas.drawRect(frameRect, framePaint)
        // 诊断条最后绘制，避免被压暗层与照片覆盖导致难以辨认。
        drawDebugOverlay(canvas)
    }

    /** debug 构建的诊断条：深色衬底 + 红字，显示最近一次触摸事件的状态。 */
    private fun drawDebugOverlay(canvas: Canvas) {
        if (!BuildConfig.DEBUG) {
            return
        }
        canvas.drawRect(0f, 0f, width.toFloat(), 40f, debugBackingPaint)
        canvas.drawText(lastDebugText, 12f, 28f, debugPaint)
    }

    private fun layoutFrame() {
        if (width == 0 || height == 0 || frameAspect <= 0f) {
            return
        }

        val padding = 12f * resources.displayMetrics.density
        val maxWidth = width - 2 * padding
        val maxHeight = height - 2 * padding
        val frameWidth: Float
        val frameHeight: Float
        if (maxWidth / maxHeight > frameAspect) {
            frameHeight = maxHeight
            frameWidth = frameHeight * frameAspect
        } else {
            frameWidth = maxWidth
            frameHeight = frameWidth / frameAspect
        }
        frameRect.set(
            (width - frameWidth) / 2f,
            (height - frameHeight) / 2f,
            (width + frameWidth) / 2f,
            (height + frameHeight) / 2f
        )

        val bitmap = previewBitmap
        if (bitmap != null && !matrixInitialized) {
            resetToCover(bitmap)
            matrixInitialized = true
        }
    }

    /** 居中 COVER：以能覆盖取景框的最小缩放起步，照片中心对准框中心。 */
    private fun resetToCover(bitmap: Bitmap) {
        imageMatrix.reset()
        val scale = max(
            frameRect.width() / bitmap.width,
            frameRect.height() / bitmap.height
        )
        imageMatrix.setScale(scale, scale)
        val mapped = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        imageMatrix.mapRect(mapped)
        imageMatrix.postTranslate(
            frameRect.centerX() - mapped.centerX(),
            frameRect.centerY() - mapped.centerY()
        )
        minScale = scale
        // 缩放上限取 4×：上限越高，缩回时所需的指距压缩比越大，
        // 受取景框尺寸与手指并拢的物理极限限制，高倍率下会「很难缩小」。
        maxScale = scale * 4f
        clampTranslation()
    }

    /** 平移修正：保证取景框四边都在照片范围内。 */
    private fun clampTranslation() {
        val bitmap = previewBitmap ?: return
        val mapped = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        imageMatrix.mapRect(mapped)

        var dx = 0f
        var dy = 0f
        if (mapped.left > frameRect.left) {
            dx = frameRect.left - mapped.left
        } else if (mapped.right < frameRect.right) {
            dx = frameRect.right - mapped.right
        }
        if (mapped.top > frameRect.top) {
            dy = frameRect.top - mapped.top
        } else if (mapped.bottom < frameRect.bottom) {
            dy = frameRect.bottom - mapped.bottom
        }
        if (dx != 0f || dy != 0f) {
            imageMatrix.postTranslate(dx, dy)
        }
    }

    /** 两指（pointer 0 与 pointer 1）间距。 */
    private fun pointerSpan(event: MotionEvent): Float {
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
    }
}
