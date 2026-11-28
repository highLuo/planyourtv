package com.kmika.tvquiz.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.kmika.tvquiz.R
import com.kmika.tvquiz.core.compatColor

/**
 * 电视遥控器用的「左右滑」开关。
 *
 * 为什么不用系统 SwitchCompat：
 * - 系统开关在 TV 上默认不可聚焦，左右键不会落到它身上，只能靠父容器 click 触发，手感像按钮；
 * - 系统开关的 thumb 动画依赖 touch 模式的拖拽，遥控器操作时几乎没有「滑动」的视觉反馈。
 *
 * 这里自绘：圆角轨道 + 圆形滑钮，切换时滑钮做 180ms 位移和颜色过渡，
 * 家长按左键归位、右键推过去、按 OK 也能直接切换，视觉上就是「滑了一下」。
 */
class ToggleSwitch(context: Context) : View(context) {

    private val trackOn = context.compatColor(R.color.accent)
    private val trackOff = context.compatColor(R.color.bg_card_light)
    private val knobColor = context.compatColor(R.color.text_primary)
    private val knobColorOff = context.compatColor(R.color.text_secondary)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    private val rect = RectF()

    /** 0 = 关，1 = 开；动画过程中是中间值 */
    private var progress = 0f

    var isChecked: Boolean = false
        private set

    private var animator: ValueAnimator? = null

    init {
        isFocusable = false
        isClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        labelPaint.textSize = dp(15f)
        setChecked(false, animate = false)
    }

    /** 当前是否为开；[animate] 为 true 时滑钮滑动过去 */
    fun setChecked(checked: Boolean, animate: Boolean = true) {
        if (isChecked == checked && animator == null) {
            invalidate()
            return
        }
        isChecked = checked
        val target = if (checked) 1f else 0f
        animator?.cancel()
        if (!animate) {
            progress = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** 取反并动画，返回切换后的状态 */
    fun toggle(): Boolean {
        setChecked(!isChecked, animate = true)
        return isChecked
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(dp(104f).toInt(), widthMeasureSpec)
        val h = resolveSize(dp(52f).toInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val pad = dp(3f)
        val h = height.toFloat() - pad * 2
        val w = width.toFloat()
        val radius = h / 2f

        // 轨道：开是 accent 绿，关是深色底
        trackPaint.color = blend(trackOff, trackOn, progress)
        rect.set(pad, pad, w - pad, height - pad)
        canvas.drawRoundRect(rect, radius, radius, trackPaint)

        // 滑钮：从左侧滑到右侧
        val knobR = radius - dp(3f)
        val travel = (w - pad * 2) - knobR * 2
        val cx = pad + knobR + travel * progress
        val cy = height / 2f
        knobPaint.color = blend(knobColorOff, knobColor, progress)
        canvas.drawCircle(cx, cy, knobR, knobPaint)

        // 轨道上的文字提示：滑钮在右时左侧显示「开」，滑钮在左时右侧显示「关」
        val baseline = cy - (labelPaint.descent() + labelPaint.ascent()) / 2f
        if (progress < 0.9f) {
            labelPaint.color = context.compatColor(R.color.text_secondary)
            canvas.drawText("关", w - pad - radius, baseline, labelPaint)
        }
        if (progress > 0.1f) {
            // 绿轨道上的字用实心深色：半透明深色叠在 accent 上仍偏亮，电视上发糊
            labelPaint.color = context.compatColor(R.color.switch_label_on)
            canvas.drawText("开", pad + radius, baseline, labelPaint)
        }
    }

    private fun blend(from: Int, to: Int, t: Float): Int {
        val tt = t.coerceIn(0f, 1f)
        val a = (android.graphics.Color.alpha(from) + (android.graphics.Color.alpha(to) - android.graphics.Color.alpha(from)) * tt).toInt()
        val r = (android.graphics.Color.red(from) + (android.graphics.Color.red(to) - android.graphics.Color.red(from)) * tt).toInt()
        val g = (android.graphics.Color.green(from) + (android.graphics.Color.green(to) - android.graphics.Color.green(from)) * tt).toInt()
        val b = (android.graphics.Color.blue(from) + (android.graphics.Color.blue(to) - android.graphics.Color.blue(from)) * tt).toInt()
        return android.graphics.Color.argb(a, r, g, b)
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics
    )
}
