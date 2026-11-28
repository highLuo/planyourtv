package com.kmika.tvquiz.core

import android.content.Context
import android.content.res.Configuration
import android.util.Log
import kotlin.math.abs

/**
 * 界面等比缩放。
 *
 * 电视机的物理分辨率跨度很大：720p / 1080p / 4K 都可能出现，而 Android TV 的
 * 逻辑宽度（dp）并不总是 960dp。若字号与间距写死成 dp/sp，结果就是：
 * - 4K 电视上文字偏小、界面缩在中间一小块；
 * - 低分辨率设备上文字相对过大，题干和选项互相挤压。
 *
 * 这里的做法是「以 960dp 逻辑宽度为基准，整体缩放 density」：
 * densityDpi 乘以 scale 之后，dp 与 sp 一起等比放大/缩小，
 * 布局比例与字号比例完全同步 —— 不用逐处改字号，也不会出现字号与间距不同步的问题。
 *
 * 缩放后布局仍然靠 [com.kmika.tvquiz.ui.QuizUi] 内部的自适应字号兜底，
 * 因此不会因为放大而把文字挤出屏幕或被截断。
 */
object UiScale {

    private const val TAG = "UiScale"

    /** 设计基准：1080p 电视常见逻辑宽度 960dp */
    private const val BASE_WIDTH_DP = 960f

    /** 缩放上下限：低于 0.85 字会糊，高于 2.2 相当于 4K 以上，留点余量 */
    private const val MIN_SCALE = 0.85f
    private const val MAX_SCALE = 2.2f

    /** 与 1 的差异小于该值时不动手，避免无意义的 Context 重建 */
    private const val EPS = 0.02f

    /** 当前上下文的等比缩放系数 */
    fun scaleOf(base: Context): Float {
        val dm = base.resources.displayMetrics
        if (dm.density <= 0f) return 1f
        val widthDp = dm.widthPixels / dm.density
        if (widthDp <= 0f) return 1f
        return (widthDp / BASE_WIDTH_DP).coerceIn(MIN_SCALE, MAX_SCALE)
    }

    /**
     * 返回一个按等比缩放后的 Context：dp / sp 全部随屏幕宽度同步放大或缩小。
     * 浮动窗口（悬浮窗）也要走这里，否则和 Activity 的观感会不一致。
     */
    fun wrap(base: Context): Context {
        val scale = scaleOf(base)
        if (abs(scale - 1f) < EPS) return base
        return try {
            val dm = base.resources.displayMetrics
            val cfg = Configuration(base.resources.configuration)
            cfg.densityDpi = (dm.densityDpi * scale).toInt().coerceAtLeast(72)
            // 系统字体放大选项会让比例失控，这里统一按 1.0 处理，缩放只由屏幕宽度决定
            cfg.fontScale = 1f
            base.createConfigurationContext(cfg)
        } catch (t: Throwable) {
            Log.w(TAG, "等比缩放失败，退回原始 Context: ${t.message}")
            base
        }
    }
}
