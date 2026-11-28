package com.kmika.tvquiz

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.WindowManager
import com.kmika.tvquiz.core.KioskLock
import com.kmika.tvquiz.data.QuizEngine
import java.lang.ref.WeakReference

/**
 * 弹题通道：1.0.18 起悬浮窗已下线，这里就是唯一的答题界面。
 *
 * 说明：Android 10 起后台启动 Activity 受限，本应用持有 SYSTEM_ALERT_WINDOW 即豁免，
 *      未授权时靠无障碍服务 / 前台服务通知兜底；
 * 两个权限都没有时只能由用户手动打开。M1 阶段不做无障碍服务保底。
 *
 * 界面本体与接线全部来自 [QuizPageActivity]，与启动页做题页 [MainActivity] 完全一致，
 * 只有「本轮结束后」的收尾不同：这里是弹窗链路，答对即收。
 */
class QuizActivity : QuizPageActivity() {

    companion object {
        private const val TAG = "QuizActivity"

        /** 正在前台显示（onResume~onPause） */
        @Volatile
        var isVisible: Boolean = false
            private set

        /**
         * 实例是否存在（onCreate~onDestroy）。
         *
         * 守护判断「已有答题窗」必须看这个而不是 [isVisible]：系统弹层、通知栏、
         * 短暂切换都会让 onPause 把 isVisible 打成 false，若据此判定「没有答题窗」，
         * 守护会每 3 秒重新 startActivity 一次，表现就是屏幕反复闪。
         */
        @Volatile
        var isAlive: Boolean = false
            private set

        /** 最近一次 onPause 的时刻：给瞬态失焦留一个宽限窗口 */
        @Volatile
        private var lastPauseAt: Long = 0L

        /**
         * 答题页是否「仍占着屏幕」。
         *
         * onPause 后 2.5 秒内仍算占屏：这段时间多是被系统弹层/切前台瞬间带走，
         * 不该马上触发一次重新拉起。
         */
        fun isShowing(): Boolean {
            if (isVisible) return true
            if (!isAlive) return false
            val pausedAt = lastPauseAt
            return pausedAt > 0L &&
                android.os.SystemClock.elapsedRealtime() - pausedAt < SHOW_GRACE_MS
        }

        private const val SHOW_GRACE_MS = 2_500L

        private var ref: WeakReference<QuizActivity>? = null

        fun launch(ctx: Context) {
            val i = Intent(ctx, QuizActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
            ctx.startActivity(i)
        }

        /**
         * 强制收窗：先解除 LockTask 再 finish。
         *
         * LockTask 期间系统拒绝 finish 任务根，所以必须先 stopLockTask；
         * 守护被家长关闭、状态损坏等场景都由这里兜底收尾。
         */
        fun closeIfAlive() {
            ref?.get()?.let {
                KioskLock.exit(it)
                if (!it.isFinishing) it.finish()
                isVisible = false
            }
        }

        /** 答题页被 HOME 顶掉后重新拉回前台 */
        fun bringToFront(ctx: Context) {
            val i = Intent(ctx, QuizActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
            try {
                ctx.startActivity(i)
            } catch (t: Throwable) {
                Log.w(TAG, "拉回答题 Activity 失败: ${t.message}")
            }
        }

        fun refreshIfVisible() {
            val a = ref?.get() ?: return
            a.runOnUiThread { a.refresh() }
        }

        fun finishIfVisible() {
            val a = ref?.get() ?: return
            a.runOnUiThread {
                // 锁态下任务根不允许 finish，先解锁
                KioskLock.exit(a)
                a.finish()
            }
        }

        /** 守护服务走悬浮窗失败时，由 Activity 承担答错讲解 */
        fun revealWrongIfVisible(wrong: QuizEngine.Result.Wrong) {
            val a = ref?.get() ?: return
            a.runOnUiThread { a.showWrongExplanation(wrong) }
        }

        fun notifyExhausted() {
            val a = ref?.get() ?: return
            a.runOnUiThread { a.ui?.showFeedback("题库暂时用完了，请家长检查题库") }
        }
    }

    override val pageTag: String = TAG

    /** 弹题通道承担 HOME 逃逸兜底：离开就立刻把自己顶回前台 */
    override val supportsPullBack: Boolean = true

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        hideSystemUi()

        ref = WeakReference(this)
        // 从 onCreate 起就算「有答题窗」：onCreate~onResume 之间守护不该再 launch 一次
        isAlive = true
        lastPauseAt = 0L

        if (!QuizEngine.isPending()) {
            Log.i(TAG, "没有待答题，直接结束")
            KioskLock.exit(this)
            finish()
            return
        }
        // 不在这里 refresh：父类 onResume 会统一渲染一次。
        // 若这里也刷一遍，冷启动到 onResume 之间会连续 render 三次，
        // 低端电视上一次合成来不及完成，表现就是「白闪一下」。
    }

    /** 弹窗链路：没有 pending 就不该显示 */
    override fun ensureRound(): Boolean = QuizEngine.isPending()

    /** 答对 / 家长解锁后收掉这一页 */
    override fun onRoundFinished() {
        // LockTask 未解除时任务根不允许被 finish，必须先 stopLockTask
        KioskLock.exit(this)
        finish()
    }

    override fun onResume() {
        // 先占位再 super.onResume()：父类 onResume 里就会 refresh 出题，
        // 这一步必须在守护服务看来「答题窗已经在前台」，否则会被自己的保活逻辑顶掉
        isVisible = true
        super.onResume()
        hideSystemUi()
        // 父类 onResume 已经 refresh() 过一次，这里不能再刷：
        // 重复 render 会重建选项文字并重排字号，焦点与绘制都会被重置一次，
        // 电视上看到的就是「闪一下 + 焦点跳回」。只有父类被 roundClosed 挡掉时才需要补。
    }

    override fun onPause() {
        isVisible = false
        lastPauseAt = android.os.SystemClock.elapsedRealtime()
        super.onPause()
    }

    override fun onDestroy() {
        isVisible = false
        isAlive = false
        ref = null
        super.onDestroy()
    }
}
