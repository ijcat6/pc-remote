package com.github.pcremote

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import kotlin.math.roundToInt

/**
 * 统一管理原 res/drawable/ 下的圆角背景、水波纹、状态圆点与小图标，
 * 避免维护十余个碎片化 XML 文件并减少启动时的 XML 解析开销。
 */
internal object UiDrawables {

    private fun dp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)

    private fun strokePx(context: Context): Int = maxOf(1, dp(context, 1f).roundToInt())

    fun roundedBox(context: Context, fillColorRes: Int, borderColorRes: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp)
            setColor(context.getColor(fillColorRes))
            setStroke(strokePx(context), context.getColor(borderColorRes))
        }

    fun pill(context: Context, fillColorRes: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, 999f)
            setColor(context.getColor(fillColorRes))
        }

    fun rippleSolid(context: Context, fillColorRes: Int, rippleColorRes: Int, radiusDp: Float): RippleDrawable {
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp)
            setColor(context.getColor(fillColorRes))
        }
        return RippleDrawable(ColorStateList.valueOf(context.getColor(rippleColorRes)), content, null)
    }

    fun rippleCard(
        context: Context,
        fillColorRes: Int,
        borderColorRes: Int,
        rippleColorRes: Int,
        radiusDp: Float
    ): RippleDrawable {
        val content = roundedBox(context, fillColorRes, borderColorRes, radiusDp)
        return RippleDrawable(ColorStateList.valueOf(context.getColor(rippleColorRes)), content, null)
    }

    fun statusDot(context: Context, color: Int, sizeDp: Float = 7f): GradientDrawable {
        val sizePx = dp(context, sizeDp).roundToInt()
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(sizePx, sizePx)
            setColor(color)
        }
    }

    fun iconSettings(context: Context, color: Int): Drawable =
        VectorIconDrawable(dp(context, 16f).roundToInt(), color, 2.1f) { canvas, paint ->
            canvas.drawLine(4f, 7f, 14f, 7f, paint)
            canvas.drawLine(18f, 7f, 20f, 7f, paint)
            canvas.drawLine(4f, 17f, 8f, 17f, paint)
            canvas.drawLine(12f, 17f, 20f, 17f, paint)
            canvas.drawCircle(16f, 7f, 2.5f, paint)
            canvas.drawCircle(10f, 17f, 2.5f, paint)
        }

    fun iconRefresh(context: Context, color: Int = Color.WHITE): Drawable =
        VectorIconDrawable(dp(context, 18f).roundToInt(), color, 2.2f) { canvas, paint ->
            canvas.drawArc(4f, 4f, 20f, 20f, 0f, 315f, false, paint)
            val arrow = Path().apply {
                moveTo(20f, 4f)
                lineTo(20f, 9f)
                lineTo(15f, 9f)
            }
            canvas.drawPath(arrow, paint)
        }

    fun iconLock(context: Context, color: Int = Color.WHITE): Drawable =
        VectorIconDrawable(dp(context, 18f).roundToInt(), color, 2.1f) { canvas, paint ->
            val shackle = Path().apply {
                moveTo(7f, 11f)
                lineTo(7f, 8f)
                arcTo(7f, 3f, 17f, 13f, 180f, 180f, false)
                lineTo(17f, 11f)
            }
            canvas.drawPath(shackle, paint)
            canvas.drawRoundRect(4f, 11f, 20f, 21f, 2f, 2f, paint)
        }

    fun iconSleep(context: Context, color: Int = Color.WHITE): Drawable =
        VectorIconDrawable(dp(context, 18f).roundToInt(), color, 2.1f) { canvas, paint ->
            // 与原 SVG 月牙路径几何等价（外弧圆心 12.58,11.42 r=8.5；内弧圆心 15,9 r=7.78）
            val moon = Path().apply {
                moveTo(20.5f, 14.5f)
                arcTo(4.076f, 2.924f, 21.076f, 19.924f, 21.217f, 227.566f, false)
                arcTo(7.222f, 1.222f, 22.778f, 16.778f, -135f, -180f, false)
                close()
            }
            canvas.drawPath(moon, paint)
        }

    private class VectorIconDrawable(
        private val sizePx: Int,
        color: Int,
        strokeWidth: Float,
        private val drawer: (Canvas, Paint) -> Unit
    ) : Drawable() {

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            this.strokeWidth = strokeWidth
            this.color = color
        }

        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.scale(w / 24f, h / 24f)
            drawer(canvas, paint)
            canvas.restore()
        }

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
