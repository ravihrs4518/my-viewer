package com.example.myviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class AnnotationCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class ToolMode {
        NONE,
        PEN,
        HIGHLIGHTER,
        TEXT_STAMP
    }

    sealed class AnnotationItem {
        data class StrokeItem(
            val points: MutableList<PointF>,
            val isHighlighter: Boolean,
            val strokeWidthFraction: Float
        ) : AnnotationItem()

        data class TextStampItem(
            val text: String,
            val nx: Float,
            val ny: Float,
            val textSizeFraction: Float = 0.042f
        ) : AnnotationItem()
    }

    private sealed class UndoRecord {
        data object LastAnnotation : UndoRecord()
        data class BitmapSnapshot(
            val previousBitmap: Bitmap,
            val previousAnnotations: List<AnnotationItem>
        ) : UndoRecord()
    }

    private var baseBitmap: Bitmap? = null
    private var isGrayscale: Boolean = false
    private var currentTool: ToolMode = ToolMode.NONE

    private var annotations: MutableList<AnnotationItem> = mutableListOf()
    private val undoStack: ArrayDeque<UndoRecord> = ArrayDeque()
    private var activeStroke: AnnotationItem.StrokeItem? = null

    private val imageRect = RectF()
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val grayscaleFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
    private val drawPath = Path()

    var onStampTapRequested: ((nx: Float, ny: Float) -> Unit)? = null
    var onStateChanged: (() -> Unit)? = null

    fun setBitmap(bitmap: Bitmap?, resetState: Boolean = true) {
        baseBitmap = bitmap
        if (resetState) {
            isGrayscale = false
            annotations = mutableListOf()
            undoStack.clear()
            activeStroke = null
            currentTool = ToolMode.NONE
        }
        updateImageRect()
        invalidate()
        onStateChanged?.invoke()
    }

    fun setPageBitmapAndAnnotations(bitmap: Bitmap?, pageAnnotations: MutableList<AnnotationItem>) {
        baseBitmap = bitmap
        isGrayscale = false
        annotations = pageAnnotations
        undoStack.clear()
        // Populate undo entries corresponding to annotations already present on this PDF page
        repeat(pageAnnotations.size) {
            undoStack.addLast(UndoRecord.LastAnnotation)
        }
        activeStroke = null
        updateImageRect()
        invalidate()
        onStateChanged?.invoke()
    }

    fun getCurrentAnnotations(): MutableList<AnnotationItem> = annotations

    fun setToolMode(mode: ToolMode) {
        currentTool = mode
        invalidate()
    }

    fun getToolMode(): ToolMode = currentTool

    fun toggleGrayscale(): Boolean {
        isGrayscale = !isGrayscale
        invalidate()
        onStateChanged?.invoke()
        return isGrayscale
    }

    fun isGrayscaleEnabled(): Boolean = isGrayscale

    fun rotate90(): Boolean {
        val src = baseBitmap ?: return false
        pushBitmapUndoSnapshot(src)

        val matrix = Matrix().apply { postRotate(90f) }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        baseBitmap = rotated

        // Transform existing normalized annotations clockwise 90°: (x, y) -> (1 - y, x)
        val transformed = annotations.map { item ->
            when (item) {
                is AnnotationItem.StrokeItem -> {
                    val newPoints = item.points.map { pt -> PointF(1f - pt.y, pt.x) }.toMutableList()
                    item.copy(points = newPoints)
                }
                is AnnotationItem.TextStampItem -> {
                    item.copy(nx = 1f - item.ny, ny = item.nx)
                }
            }
        }
        annotations.clear()
        annotations.addAll(transformed)

        updateImageRect()
        invalidate()
        onStateChanged?.invoke()
        return true
    }

    fun centerCrop(): Boolean {
        val src = baseBitmap ?: return false
        val w = src.width
        val h = src.height
        if (w < 40 || h < 40) return false

        val cropW: Int
        val cropH: Int
        val minDim = min(w, h)
        if (abs(w - h) > minDim * 0.05f) {
            // Center square crop
            cropW = minDim
            cropH = minDim
        } else {
            // Already nearly square: crop center 80%
            cropW = max(32, (w * 0.80f).toInt())
            cropH = max(32, (h * 0.80f).toInt())
        }

        val left = (w - cropW) / 2
        val top = (h - cropH) / 2
        pushBitmapUndoSnapshot(src)

        val cropped = Bitmap.createBitmap(src, left, top, cropW, cropH)
        baseBitmap = cropped

        val leftFrac = left.toFloat() / w.toFloat()
        val topFrac = top.toFloat() / h.toFloat()
        val widthFrac = cropW.toFloat() / w.toFloat()
        val heightFrac = cropH.toFloat() / h.toFloat()

        val remapped = mutableListOf<AnnotationItem>()
        for (item in annotations) {
            when (item) {
                is AnnotationItem.StrokeItem -> {
                    val pts = item.points.map { pt ->
                        PointF(
                            (pt.x - leftFrac) / widthFrac,
                            (pt.y - topFrac) / heightFrac
                        )
                    }.filter { it.x in -0.2f..1.2f && it.y in -0.2f..1.2f }.toMutableList()
                    if (pts.isNotEmpty()) {
                        remapped.add(item.copy(points = pts))
                    }
                }
                is AnnotationItem.TextStampItem -> {
                    val newNx = (item.nx - leftFrac) / widthFrac
                    val newNy = (item.ny - topFrac) / heightFrac
                    if (newNx in 0f..1f && newNy in 0f..1f) {
                        remapped.add(item.copy(nx = newNx, ny = newNy))
                    }
                }
            }
        }
        annotations.clear()
        annotations.addAll(remapped)

        updateImageRect()
        invalidate()
        onStateChanged?.invoke()
        return true
    }

    fun addTextStamp(text: String, nx: Float = 0.5f, ny: Float = 0.5f) {
        val clean = text.trim()
        if (clean.isEmpty() || baseBitmap == null) return
        annotations.add(
            AnnotationItem.TextStampItem(
                text = clean,
                nx = nx.coerceIn(0.05f, 0.95f),
                ny = ny.coerceIn(0.05f, 0.95f)
            )
        )
        undoStack.addLast(UndoRecord.LastAnnotation)
        invalidate()
        onStateChanged?.invoke()
    }

    fun canUndo(): Boolean = undoStack.isNotEmpty() || annotations.isNotEmpty()

    fun undo(): Boolean {
        if (undoStack.isNotEmpty()) {
            when (val record = undoStack.removeLast()) {
                is UndoRecord.LastAnnotation -> {
                    if (annotations.isNotEmpty()) {
                        annotations.removeAt(annotations.lastIndex)
                    }
                }
                is UndoRecord.BitmapSnapshot -> {
                    baseBitmap = record.previousBitmap
                    annotations.clear()
                    annotations.addAll(record.previousAnnotations)
                    updateImageRect()
                }
            }
            invalidate()
            onStateChanged?.invoke()
            return true
        }
        if (annotations.isNotEmpty()) {
            annotations.removeAt(annotations.lastIndex)
            invalidate()
            onStateChanged?.invoke()
            return true
        }
        return false
    }

    fun hasUnsavedAnnotations(): Boolean = annotations.isNotEmpty() || isGrayscale || undoStack.isNotEmpty()

    fun exportFlattenedBitmap(): Bitmap? {
        val src = baseBitmap ?: return null
        return renderFlattenedBitmap(src, annotations, isGrayscale)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateImageRect()
    }

    private fun updateImageRect() {
        val bmp = baseBitmap
        if (bmp == null || width == 0 || height == 0) {
            imageRect.setEmpty()
            return
        }
        val pad = resources.displayMetrics.density * 14f
        val availW = max(1f, width - pad * 2f)
        val availH = max(1f, height - pad * 2f)
        val scale = min(availW / bmp.width.toFloat(), availH / bmp.height.toFloat())
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
        val left = (width - drawW) / 2f
        val top = (height - drawH) / 2f
        imageRect.set(left, top, left + drawW, top + drawH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = baseBitmap ?: return
        if (imageRect.isEmpty) {
            updateImageRect()
        }
        if (imageRect.isEmpty) return

        // Subtle document frame elevation shadow
        val shadowOffset = resources.displayMetrics.density * 3f
        canvas.drawRect(
            imageRect.left + shadowOffset,
            imageRect.top + shadowOffset,
            imageRect.right + shadowOffset,
            imageRect.bottom + shadowOffset,
            shadowPaint
        )

        bitmapPaint.colorFilter = if (isGrayscale) grayscaleFilter else null
        canvas.drawBitmap(bmp, null, imageRect, bitmapPaint)

        canvas.save()
        canvas.clipRect(imageRect)
        drawAnnotationsOnRect(canvas, imageRect, annotations, drawPath)
        activeStroke?.let { stroke ->
            drawSingleStroke(canvas, imageRect, stroke, drawPath)
        }
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (baseBitmap == null || imageRect.isEmpty) return false
        if (currentTool == ToolMode.NONE) return false

        val x = event.x
        val y = event.y

        if (currentTool == ToolMode.TEXT_STAMP) {
            if (event.actionMasked == MotionEvent.ACTION_UP && imageRect.contains(x, y)) {
                val nx = (x - imageRect.left) / imageRect.width()
                val ny = (y - imageRect.top) / imageRect.height()
                performClick()
                onStampTapRequested?.invoke(nx, ny)
            }
            return true
        }

        // Pen or Highlighter drawing
        val nx = ((x - imageRect.left) / imageRect.width()).coerceIn(0f, 1f)
        val ny = ((y - imageRect.top) / imageRect.height()).coerceIn(0f, 1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!imageRect.contains(x, y)) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                val isHighlight = currentTool == ToolMode.HIGHLIGHTER
                activeStroke = AnnotationItem.StrokeItem(
                    points = mutableListOf(PointF(nx, ny)),
                    isHighlighter = isHighlight,
                    strokeWidthFraction = if (isHighlight) 0.036f else 0.0085f
                )
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val stroke = activeStroke ?: return false
                stroke.points.add(PointF(nx, ny))
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val finished = activeStroke
                activeStroke = null
                if (finished != null && finished.points.isNotEmpty()) {
                    annotations.add(finished)
                    undoStack.addLast(UndoRecord.LastAnnotation)
                    invalidate()
                    onStateChanged?.invoke()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun pushBitmapUndoSnapshot(current: Bitmap) {
        // Keep up to 5 bitmap snapshots to prevent excessive memory usage
        val snapshotCount = undoStack.count { it is UndoRecord.BitmapSnapshot }
        if (snapshotCount >= 5) {
            val firstIdx = undoStack.indexOfFirst { it is UndoRecord.BitmapSnapshot }
            if (firstIdx >= 0) {
                undoStack.removeAt(firstIdx)
            }
        }
        val copiedAnnotations = annotations.map { item ->
            when (item) {
                is AnnotationItem.StrokeItem -> item.copy(
                    points = item.points.map { PointF(it.x, it.y) }.toMutableList()
                )
                is AnnotationItem.TextStampItem -> item.copy()
            }
        }
        undoStack.addLast(UndoRecord.BitmapSnapshot(current, copiedAnnotations))
    }

    companion object {
        private const val PEN_COLOR = 0xFFD92027.toInt() // Crisp vivid crimson red
        private const val HIGHLIGHTER_COLOR = 0x73FFE600.toInt() // Translucent bright yellow
        private const val STAMP_TEXT_COLOR = 0xFFB91C1C.toInt()
        private const val STAMP_BG_COLOR = 0xE8FFFBEB.toInt()
        private const val STAMP_BORDER_COLOR = 0xFFB91C1C.toInt()

        fun renderFlattenedBitmap(
            source: Bitmap,
            annotations: List<AnnotationItem>,
            isGrayscale: Boolean
        ): Bitmap {
            val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            if (isGrayscale) {
                bmpPaint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
            }
            canvas.drawBitmap(source, 0f, 0f, bmpPaint)
            val targetRect = RectF(0f, 0f, source.width.toFloat(), source.height.toFloat())
            drawAnnotationsOnRect(canvas, targetRect, annotations, Path())
            return output
        }

        fun drawAnnotationsOnRect(
            canvas: Canvas,
            rect: RectF,
            items: List<AnnotationItem>,
            reusablePath: Path
        ) {
            for (item in items) {
                when (item) {
                    is AnnotationItem.StrokeItem -> drawSingleStroke(canvas, rect, item, reusablePath)
                    is AnnotationItem.TextStampItem -> drawTextStamp(canvas, rect, item)
                }
            }
        }

        private fun drawSingleStroke(
            canvas: Canvas,
            rect: RectF,
            stroke: AnnotationItem.StrokeItem,
            path: Path
        ) {
            if (stroke.points.isEmpty()) return
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeCap = if (stroke.isHighlighter) Paint.Cap.SQUARE else Paint.Cap.ROUND
                color = if (stroke.isHighlighter) HIGHLIGHTER_COLOR else PEN_COLOR
                strokeWidth = max(2f, rect.width() * stroke.strokeWidthFraction)
            }

            path.reset()
            val first = stroke.points.first()
            val startX = rect.left + first.x * rect.width()
            val startY = rect.top + first.y * rect.height()

            if (stroke.points.size == 1) {
                paint.style = Paint.Style.FILL
                canvas.drawCircle(startX, startY, paint.strokeWidth / 2f, paint)
                return
            }

            path.moveTo(startX, startY)
            for (i in 1 until stroke.points.size) {
                val prev = stroke.points[i - 1]
                val curr = stroke.points[i]
                val px = rect.left + prev.x * rect.width()
                val py = rect.top + prev.y * rect.height()
                val cx = rect.left + curr.x * rect.width()
                val cy = rect.top + curr.y * rect.height()
                path.quadTo(px, py, (px + cx) / 2f, (py + cy) / 2f)
            }
            val last = stroke.points.last()
            path.lineTo(rect.left + last.x * rect.width(), rect.top + last.y * rect.height())
            canvas.drawPath(path, paint)
        }

        private fun drawTextStamp(
            canvas: Canvas,
            rect: RectF,
            stamp: AnnotationItem.TextStampItem
        ) {
            val textSizePx = max(14f, rect.width() * stamp.textSizeFraction)
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = STAMP_TEXT_COLOR
                textSize = textSizePx
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = STAMP_BG_COLOR
                style = Paint.Style.FILL
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = STAMP_BORDER_COLOR
                style = Paint.Style.STROKE
                strokeWidth = max(2f, textSizePx * 0.08f)
            }

            val cx = rect.left + stamp.nx * rect.width()
            val cy = rect.top + stamp.ny * rect.height()
            val textW = textPaint.measureText(stamp.text)
            val fm = textPaint.fontMetrics
            val textH = fm.descent - fm.ascent

            val padH = textSizePx * 0.45f
            val padV = textSizePx * 0.25f
            val box = RectF(
                cx - textW / 2f - padH,
                cy - textH / 2f - padV,
                cx + textW / 2f + padH,
                cy + textH / 2f + padV
            )
            val cornerRadius = textSizePx * 0.25f

            canvas.drawRoundRect(box, cornerRadius, cornerRadius, bgPaint)
            canvas.drawRoundRect(box, cornerRadius, cornerRadius, borderPaint)

            val baseline = cy - (fm.ascent + fm.descent) / 2f
            canvas.drawText(stamp.text, cx - textW / 2f, baseline, textPaint)
        }
    }
}
