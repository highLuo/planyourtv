package com.kmika.tvquiz

import com.kmika.tvquiz.core.Settings
import com.kmika.tvquiz.data.QuestionBank
import com.kmika.tvquiz.data.QuizEngine
import com.kmika.tvquiz.service.GuardService

/**
 * 应用启动页 = 做题页。
 *
 * 打开应用直接出一道题（不是管理页）：
 * - 题目来自与守护弹窗同一套引擎，答错换题、答对进入下一题；
 * - 右下角齿轮进入家长设置页 [SettingsActivity]（设置页内部仍需家长 PIN）；
 * - 家长看护相关的开关、设备自检、统计全部搬到设置页里。
 */
class MainActivity : QuizPageActivity() {

    companion object {
        /** 做题页是否在前台；守护服务据此避免在应用内重复弹窗 */
        @Volatile
        var isVisible: Boolean = false
            private set

        /**
         * 做题页是否「已在前台或正在启动」。
         *
         * 冷启动时 onCreate 到 onResume 之间有一小段空窗，若守护只认 [isVisible]，
         * 就会在这段空窗里把刚起来的做题页当成「残留界面」收掉——表现就是点开应用
         * 一闪退回桌面。因此这里从 onCreate 起就算「占用屏幕」，直到 onPause/onDestroy。
         */
        @Volatile
        var isForeground: Boolean = false
            private set

        /** 做题页实例（弱引用）；弹窗链路上收窗时顺手关掉它，避免后台残留可停留界面 */
        private var liveInstance: java.lang.ref.WeakReference<MainActivity>? = null

        fun closeIfAlive() {
            liveInstance?.get()?.let {
                // LockTask 期间系统拒绝 finish 任务根，必须先解锁再收窗
                com.kmika.tvquiz.core.KioskLock.exit(it)
                it.finish()
                // 立刻让出「占用屏幕」，否则守护会以为做题页还在前台而一直不弹题
                isForeground = false
            }
        }
    }

    override val pageTag: String = "MainActivity"

    /**
     * 本次启动是否还允许「当场开一轮新题」。
     *
     * 只在用户真正打开应用时消费一次。否则会出现这样一条闭环：
     * 悬浮窗答对 → 收窗 → 底下的做题页重新 onResume → 又抽一道新题
     * → 守护服务看到 pending 又弹窗，表现就是「答对了窗口不关、还继续答题」。
     */
    private var mayOpenRound = true

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        liveInstance = java.lang.ref.WeakReference(this)
        isForeground = true
        // 只有本次真正进入应用、且没有未完成的那一轮时，才允许开新一轮
        mayOpenRound = !QuizEngine.isPending()
    }

    override fun onDestroy() {
        if (liveInstance?.get() === this) liveInstance = null
        isForeground = false
        super.onDestroy()
    }

    /** 用户再次点应用图标回来（singleTask 复用实例）时，重新允许当场开题 */
    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        isForeground = true
        mayOpenRound = !QuizEngine.isPending()
    }

    override fun ensureRound(): Boolean {
        // 守护已关闭：不新建轮次（遗留 pending 由基类 refresh 统一作废）
        if (!com.kmika.tvquiz.core.Settings.enabled) return false
        if (QuizEngine.isPending()) return true
        if (!mayOpenRound) return false
        // 未就绪 ≠ 题库为空：加载中直接放弃这一次，别把状态写成「题库耗尽」
        if (!QuestionBank.isReady()) return false
        if (QuestionBank.size() == 0) return false
        mayOpenRound = false
        return QuizEngine.triggerSession()
    }

    /**
     * 答完即收窗。
     *
     * 应用只是「弹一下题」的入口，不给孩子留可停留的界面：答对（或家长 PIN 解锁）后
     * 直接 finish 回到电视，下一次观看时长到点由守护服务自动再弹出。
     */
    override fun onRoundFinished() {
        // 兜底：LockTask 未解除时 finish 会被系统拒绝（任务根不允许在锁定任务中结束）
        com.kmika.tvquiz.core.KioskLock.exit(this)
        finish()
    }

    /** 守护已关闭时展示的静态页是否已就位 */
    private var disabledPageShown = false

    /**
     * 守护被家长关掉后，点开应用不再出题、也不锁屏，只留一个静态提示页。
     *
     * 之前这里直接 finish()，家长从桌面点开应用只会闪一下退回电视，
     * 看起来像「应用打不开」；现在给一个「守护已关闭」的说明 + 进设置的入口。
     */
    override fun onGuardDisabled() {
        QuizEngine.clearPendingForDisabled()
        // 兜底：上一轮若还留着 LockTask，先解除，避免静态页也被锁在任务里
        com.kmika.tvquiz.core.KioskLock.exit(this)
        showDisabledPage()
    }

    private fun showDisabledPage() {
        if (disabledPageShown) return
        disabledPageShown = true
        android.util.Log.i(pageTag, "守护已关闭：展示静态提示页，不出题")
        val density = resources.displayMetrics.density
        val pad = (48 * density).toInt()
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(android.graphics.Color.parseColor("#101A2E"))
            setPadding(pad, pad, pad, pad)
        }
        root.addView(android.widget.TextView(this).apply {
            text = "电视小卫士"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 34f
            gravity = android.view.Gravity.CENTER
        })
        root.addView(android.widget.TextView(this).apply {
            text = "守护已关闭：孩子看电视不会再弹题。\n需要恢复守护，请进入家长设置。"
            setTextColor(android.graphics.Color.parseColor("#B8C4DA"))
            textSize = 20f
            gravity = android.view.Gravity.CENTER
            setPadding(0, (24 * density).toInt(), 0, (32 * density).toInt())
        })
        val settingsBtn = staticButton("进入家长设置", pad) { openSettings() }
        val exitBtn = staticButton("退出", pad) { finish() }
        root.addView(settingsBtn)
        root.addView(exitBtn)
        setContentView(root)
        settingsBtn.requestFocus()
    }

    /** 静态页按钮：遥控器可聚焦、聚焦高亮，OK 键直接触发 */
    private fun staticButton(
        label: String,
        pad: Int,
        onClick: () -> Unit
    ): android.widget.TextView {
        val btn = android.widget.TextView(this)
        btn.text = label
        btn.textSize = 22f
        btn.gravity = android.view.Gravity.CENTER
        btn.isFocusable = true
        btn.isClickable = true
        btn.minWidth = (220 * resources.displayMetrics.density).toInt()
        btn.setTextColor(android.graphics.Color.WHITE)
        btn.setPadding(pad, pad / 3, pad, pad / 3)
        val lp = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = pad / 3
        btn.layoutParams = lp
        fun roundRect(color: Int): android.graphics.drawable.GradientDrawable =
            android.graphics.drawable.GradientDrawable().apply {
                setColor(color)
                cornerRadius = pad / 3f
            }
        val normal = roundRect(android.graphics.Color.parseColor("#24365A"))
        val focused = roundRect(android.graphics.Color.parseColor("#3D7BFF"))
        btn.background = normal
        btn.onFocusChangeListener = android.view.View.OnFocusChangeListener { v, hasFocus ->
            if (v != null) v.background = if (hasFocus) focused else normal
        }
        btn.setOnClickListener { onClick() }
        return btn
    }

    override fun onResume() {
        // 先占位再 super.onResume()：父类 onResume 里就会 refresh 出题，
        // 这一步必须在守护服务看来「做题页已经在前台」，否则会被自己的保活逻辑顶掉
        isVisible = true
        isForeground = true
        // 做题页在前台时，遗留的弹题窗必须收掉：
        // 两个界面同时活着会各渲染一次同一道题，答完一个另一个又冒出来，
        // 遥控器焦点也会在两个窗口之间来回跳。
        // 判定用 isShowing() 而不是 isAlive：弹题窗可能刚 startActivity 还在 onCreate~onResume
        // 途中，这时收掉它会让守护 3 秒后再拉起，表现就是屏幕反复闪一下。
        if (QuizActivity.isShowing()) QuizActivity.finishIfVisible()
        // 家长在设置页重新打开守护后回来：静态页要换回做题页，否则一直停在「守护已关闭」
        if (disabledPageShown && Settings.enabled) {
            disabledPageShown = false
            mayOpenRound = true
            ui?.let { setContentView(it) }
        }
        super.onResume()
        // 答题页随时会被 finish 掉，「时间到自动弹窗」依赖守护服务常驻：这里做一次幂等拉起
        if (Settings.enabled && !GuardService.isRunning) GuardService.start(this)
    }

    override fun onPause() {
        isVisible = false
        isForeground = false
        super.onPause()
    }
}
