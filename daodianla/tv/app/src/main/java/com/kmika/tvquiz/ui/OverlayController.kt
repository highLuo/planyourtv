package com.kmika.tvquiz.ui

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.kmika.tvquiz.R
import com.kmika.tvquiz.core.OverlayAccess
import com.kmika.tvquiz.data.Question

/**
 * 全屏悬浮窗控制器。
 *
 * 关键点：
 * 1. 使用 TYPE_APPLICATION_OVERLAY（API 26+），低版本回退 TYPE_SYSTEM_ALERT；
 * 2. 显式不加 FLAG_NOT_FOCUSABLE，让窗口可以抢到遥控器按键；
 * 3. addView 成功后 1.5 秒做一次焦点自检，拿不到焦点说明这台 ROM 不放行，
 *    立刻回调 onFocusLost，由上层切换成 Activity 兜底方案。
 */
class OverlayController(private val appContext: Context) {

    companion object {
        private const val TAG = "OverlayController"
        private const val FOCUS_CHECK_DELAY = 1500L

        /** addView 之后容忍「尚未 attach」的宽限期 */
        private const val ATTACH_GRACE_MS = 1200L
    }

    private val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: QuizUi? = null

    private var showing = false

    /** 最近一次 addView 成功的时刻（uptimeMillis），用于容忍「刚加上还没 attach」的瞬间 */
    private var attachedAtMs = 0L

    /**
     * 窗口是否真的贴在屏幕上。
     *
     * 不能只看内部标记：窗口可能被系统/系统 UI 移除（回桌面、进程被重建、其他全屏
     * 应用抢占），标记若仍为 true，守护服务就会以为「已有答题窗」而永远跳过重弹，
     * 表现就是答完一次后再也不弹题。所以这里以 View 真实挂载为准。
     */
    var isShowing: Boolean
        get() = showing && root?.isAttachedToWindow == true
        private set(value) {
            showing = value
        }

    /** 悬浮窗当前是否持有输入焦点（拿不到焦点说明被桌面/别的应用压住了） */
    val hasFocus: Boolean
        get() = root?.hasWindowFocus() == true

    /**
     * 是否具备悬浮窗权限（改造项 ⑦）。
     *
     * 旧实现只看 `Settings.canDrawOverlays`，真机上误判极多：
     * 部分电视 ROM 把开关写在 proprietary 字段里、Settings 读作 false 但实际能画；
     * 反过来也有 Settings 为 true、AppOps 已被系统静默拒绝的情况。
     * 现在统一交给 [OverlayAccess] 做三源合并（Settings / AppOps / 1×1 透明探针）。
     */
    fun canDrawOverlays(): Boolean = OverlayAccess.canDraw(appContext)

    /**
     * @return true 表示已经成功贴在屏幕上
     */
    fun show(
        question: Question,
        order: List<Int>,
        wrongCount: Int,
        onSelect: (Int) -> Unit,
        onPinVerified: () -> Unit,
        onFocusLost: () -> Unit,
        onUserAction: (() -> Unit)? = null,
        onSettingsClick: (() -> Unit)? = null,
        onExitStudy: (() -> Unit)? = null
    ): Boolean {
        // 1.0.18：悬浮窗能力已整体下线（大量电视 ROM 不支持或抢不到遥控器焦点）。
        // 保留方法签名只为兼容既有调用点，任何情况下都不再创建窗口，一律交给整屏答题页。
        Log.i(TAG, "悬浮窗已停用，改由整屏答题页承载")
        return false
        // 原窗口创建逻辑（addView / 焦点自检）已随功能下线一并移除，
        // 方法体内只保留上面的直接返回。
    }

    /**
     * 把已有悬浮窗重新贴到最顶层。
     *
     * 孩子按 HOME 回到桌面时，部分 ROM 会把覆盖层压到桌面之下（或直接收走），
     * 表现为「按 HOME 就跑掉了」。重新 remove + add 一次即可顶回最上层。
     */
    fun bringToFront(): Boolean {
        val v = root ?: return false
        if (!canDrawOverlays()) return false
        val params = (v.layoutParams as? WindowManager.LayoutParams) ?: buildParams()
        return try {
            try {
                wm.removeViewImmediate(v)
            } catch (t: Throwable) {
                Log.w(TAG, "置顶前移除旧窗口失败: ${t.message}")
            }
            wm.addView(v, params)
            attachedAtMs = SystemClock.uptimeMillis()
            isShowing = true
            Log.i(TAG, "答题悬浮窗已重新置顶")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "悬浮窗重新置顶失败: ${t.message}")
            false
        }
    }

    /** 答错换题：原地刷新内容，不重建窗口 */
    fun render(question: Question, order: List<Int>, wrongCount: Int, flashWrong: Boolean) {
        val v = root ?: return
        if (!isShowing) return
        v.render(question, order, wrongCount, flashWrong)
    }

    /** 答错讲解：在悬浮窗内就地展示正确答案与解析 */
    fun revealWrong(
        question: Question,
        order: List<Int>,
        chosenDisplayIndex: Int,
        correctDisplayIndex: Int,
        onDone: () -> Unit
    ) {
        val v = root ?: return
        if (!isShowing) return
        v.revealWrong(question, order, chosenDisplayIndex, correctDisplayIndex, onDone)
    }

    fun flash(text: String, holdMs: Long = QuizUi.DEFAULT_FEEDBACK_MS) {
        root?.showFeedback(text, holdMs)
    }

    fun dismiss() {
        val v = root ?: return
        root = null
        isShowing = false
        attachedAtMs = 0L
        try {
            v.stopElapsedTicker()
            wm.removeViewImmediate(v)
        } catch (t: Throwable) {
            Log.w(TAG, "removeView 失败: ${t.message}")
        }
    }

    fun isPinPadShowing(): Boolean = root?.isPinPadShowing() == true

    private fun buildParams(): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }

        return WindowManager.LayoutParams().apply {
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            this.type = type
            format = PixelFormat.OPAQUE
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
            // 刻意不设置 FLAG_NOT_FOCUSABLE / FLAG_NOT_TOUCH_MODAL：需要拿遥控器按键和触摸

            // LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS 是 API 30 才加入的常量，
            // API 22 老电视没有刘海概念，整段跳过。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }
    }
}
