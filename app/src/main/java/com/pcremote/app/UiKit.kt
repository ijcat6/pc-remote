package com.pcremote.app

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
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
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import kotlin.math.roundToInt

/**
 * 统一管理 Android 13-16 系统栏适配、圆角/水波纹背景与零分配矢量小图标。
 * 所有图标 Path 均在初始化时预构建，绘制帧零对象分配。
 */
internal object UiKit {

    fun setupEdgeToEdge(activity: Activity, insetTarget: View) {
        val window = activity.window
        window.setDecorFitsSystemWindows(false)
        window.isNavigationBarContrastEnforced = false

        val isNight = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (isNight) 0 else mask, mask)

        insetTarget.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }
        insetTarget.requestApplyInsets()
    }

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

    fun iconSettings(context: Context, color: Int): Drawable {
        val path = Path().apply {
            moveTo(4f, 7f); lineTo(13.5f, 7f)
            moveTo(18.5f, 7f); lineTo(20f, 7f)
            moveTo(4f, 17f); lineTo(7.5f, 17f)
            moveTo(12.5f, 17f); lineTo(20f, 17f)
            addCircle(16f, 7f, 2.5f, Path.Direction.CW)
            addCircle(10f, 17f, 2.5f, Path.Direction.CW)
        }
        return PrebuiltPathDrawable(dp(context, 16f).roundToInt(), color, 2.1f, path)
    }

    fun iconRefresh(context: Context, color: Int = Color.WHITE): Drawable {
        val path = Path().apply {
            addArc(4f, 4f, 20f, 20f, 20f, 305f)
            moveTo(19.2f, 3.6f)
            lineTo(18.8f, 8.2f)
            lineTo(14.2f, 7.8f)
        }
        return PrebuiltPathDrawable(dp(context, 18f).roundToInt(), color, 2.2f, path)
    }

    fun iconLock(context: Context, color: Int = Color.WHITE): Drawable {
        val path = Path().apply {
            moveTo(7.5f, 11f)
            lineTo(7.5f, 8f)
            arcTo(7.5f, 3.5f, 16.5f, 12.5f, 180f, 180f, false)
            lineTo(16.5f, 11f)
            addRoundRect(4.5f, 11f, 19.5f, 20.5f, 2.2f, 2.2f, Path.Direction.CW)
        }
        return PrebuiltPathDrawable(dp(context, 18f).roundToInt(), color, 2.1f, path)
    }

    fun iconSleep(context: Context, color: Int = Color.WHITE): Drawable {
        val path = Path().apply {
            moveTo(20.5f, 14.5f)
            arcTo(4.076f, 2.924f, 21.076f, 19.924f, 21.217f, 227.566f, false)
            arcTo(7.222f, 1.222f, 22.778f, 16.778f, -135f, -180f, false)
            close()
        }
        return PrebuiltPathDrawable(dp(context, 18f).roundToInt(), color, 2.1f, path)
    }

    private class PrebuiltPathDrawable(
        private val sizePx: Int,
        color: Int,
        strokeWidth: Float,
        private val path: Path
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
            canvas.drawPath(path, paint)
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
