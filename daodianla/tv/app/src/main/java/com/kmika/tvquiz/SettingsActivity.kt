package com.kmika.tvquiz

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings as SysSettings
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.kmika.tvquiz.core.ExternalUi
import com.kmika.tvquiz.core.KioskLock
import com.kmika.tvquiz.core.OverlayAccess
import com.kmika.tvquiz.core.PinStore
import com.kmika.tvquiz.core.compatColor
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings
import com.kmika.tvquiz.core.StateStore
import com.kmika.tvquiz.core.UpdateManager
import com.kmika.tvquiz.data.QuestionBank
import com.kmika.tvquiz.data.QuizEngine
import com.kmika.tvquiz.service.BootReceiver
import com.kmika.tvquiz.service.GuardDeviceAdmin
import com.kmika.tvquiz.service.GuardKeeper
import com.kmika.tvquiz.service.GuardRevivalListener
import com.kmika.tvquiz.service.GuardService
import com.kmika.tvquiz.service.PermissionHealer
import com.kmika.tvquiz.service.SettingsGuard
import com.kmika.tvquiz.service.WatchDetector
import com.kmika.tvquiz.ui.PinPadView
import com.kmika.tvquiz.ui.ToggleSwitch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 家长设置页 —— 全应用唯一的管理入口（做题页右下角齿轮 / 通知栏 都进这里）。
 *
 * 进入前必须先过家长 PIN，避免孩子自己改配置。
 *
 * 页面结构（三个选项卡，遥控器左右切换）：
 * - 状态：守护是否在跑、观看进度、权限自检；
 * - 功能：守护开关 / 弹窗间隔 / 年级 / 学科等全部可改项；
 * - 答题记录：累计统计 + 最近答题流水。
 *
 * 开关类功能用「左右滑」开关表示：按右键推过去（开）、按左键拨回来（关）、
 * 按 OK 直接切换。所有切换都只就地改这一个控件与相关文案，绝不重建整页，
 * 避免焦点丢失和画面闪一下。
 */
class SettingsActivity : Activity() {

    companion object {
        private const val TAG = "SettingsActivity"
        private const val REQ_NOTIFICATION = 0x301
        private const val REQ_USAGE = 0x303
        private const val REQ_ACCESS = 0x304
        private const val REQ_BATTERY = 0x305

        /**
         * 权限自检的三档口径。
         *
         * AUTO   —— 程序自己在后台做完，家长一行都不用点；
         * TAP    —— 必须落一次系统 UI 确认（权限对话框 / 系统开关页），点这一行即可跳过去；
         * ADB    —— 普通应用根本没有申请入口，只能电脑 adb 执行一次「一键命令」。
         */
        private const val TIER_AUTO = "自动完成"
        private const val TIER_TAP = "需一次点击"
        private const val TIER_ADB = "需 adb"

        /** 从系统无障碍页返回后的二次校验延迟：等 ROM 把开关真正写进 secure settings */
        private const val ACCESS_RECHECK_DELAY_MS = 1200L

        private const val TAB_STATUS = 0
        private const val TAB_FUNC = 1
        private const val TAB_RANGE = 2
        private const val TAB_RECORD = 3
        private const val TAB_LOG = 4

        private val TAB_TITLES = arrayOf("状态", "功能", "出题范围", "答题记录", "日志")

        /** 弹窗间隔候选（毫秒）：10 秒（快速验证） + 5/10/15/20/30 分钟 */
        private val INTERVALS = longArrayOf(
            10_000L,
            5 * 60_000L,
            10 * 60_000L,
            15 * 60_000L,
            20 * 60_000L,
            30 * 60_000L
        )

        /** 答题记录页一屏展示的流水条数上限 */
        private const val RECENT_LIMIT = 8

        /**
         * 家长设置页是否在前台（或正在被拉起）。
         *
         * 用「前台实例计数 + 拉起标记」判断，而不是单个布尔位：
         * CLEAR_TOP / SINGLE_TOP 拉起新实例时，旧实例的 onStop 可能晚于新实例的 onStart，
         * 若用布尔位会被旧实例回写覆盖，导致守护服务在设置页已经打开时又把题弹出来。
         */
        val isOpen: Boolean get() = liveCount > 0 || launching

        @Volatile
        private var liveCount = 0

        @Volatile
        private var launching = false

        /** 拉起设置页前先置位：堵住 startActivity 到 onStart 之间守护 tick 弹窗的空窗期 */
        fun markLaunching() {
            launching = true
        }

        /** 拉起失败时撤销置位 */
        fun clearLaunching() {
            launching = false
        }

        /** 设置页是否真的有实例在前台（用于校验 launching 是否变成了僵尸标记） */
        val isLive: Boolean get() = liveCount > 0
    }

    /** 「标签 + 值」行，值 View 留引用用于就地刷新 */
    private class Row(val root: LinearLayout, val value: TextView)

    /**
     * 当前停留在家长 PIN 门禁页（尚未进入设置页）。
     *
     * PIN 页只有 [PinPadView] 一个视图，pageHost / tabViews 等设置页视图全部还没建，
     * 此时方向键不能被设置页的按键路由接管，否则会命中未初始化的 lateinit 直接崩溃
     * （表现为按左右键设置页闪退、退回答题界面）。
     */
    private var pinGateShowing = true

    // ---------------- 框架视图 ----------------
    private lateinit var pageHost: LinearLayout
    private lateinit var pageScroll: ScrollView

    /** 右下角固定出口：焦点链要能从页内走到它，也要能从它走回页内 */
    private lateinit var backButton: TextView
    private val tabViews = ArrayList<TextView>()
    private var tabIndex = TAB_STATUS

    /** 每个选项卡上次停留的焦点行，切回来时恢复 */
    private val tabFocusRow = intArrayOf(0, 0, 0, 0)

    /** 开关行 -> 开关控件；开关控件 -> 就地切换动作（左右键滑动、OK 直接切） */
    private val switchRowOf = HashMap<View, ToggleSwitch>()
    private val switchAction = HashMap<ToggleSwitch, (Boolean) -> Unit>()

    // ---------------- 状态页 ----------------
    private var statusCard: TextView? = null
    private var progressView: TextView? = null

    /** 状态页的运行日志区：真机上不出问题时，靠它一眼看出断在哪一步 */
    private var runLogView: TextView? = null

    /** 「开机自启」行的值：区分 ROM 未派发广播 / 应用未起来 */
    private var bootAutostartValue: TextView? = null
    private var permUsageValue: TextView? = null

    /** 「无障碍守护通道」行：抗 ROM 自启拦截的最后一条兜底 */
    private var permAccessValue: TextView? = null

    /** 「深度自愈（可选）」行：是否已授予 WRITE_SECURE_SETTINGS（改造项 ② 的前提） */
    private var permDeepHealValue: TextView? = null

    /** 「通知监听复活」行：GuardRevivalListener 是否已授权（改造项 ⑥） */
    private var permNotifyValue: TextView? = null

    /** 「防卸载（设备管理员）」行（改造项 ⑩） */
    private var permAdminValue: TextView? = null

    /** 「设备所有者（锁 HOME）」行：是否已通过 adb 设为 device owner（1.0.23 根本方案） */
    private var permOwnerValue: TextView? = null

    /** 「后台弹题豁免（悬浮窗权限）」行：三源探测结果（改造项 ⑦） */
    private var permOverlayValue: TextView? = null

    /** 「电池优化白名单」行：是否已脱离 Doze 限制（Intent 一跳申请） */
    private var permBatteryValue: TextView? = null

    /** 「通知权限（弹窗提醒）」行：Android 13+ POST_NOTIFICATIONS 运行时权限 */
    private var permPostNotifyValue: TextView? = null

    /** 本次进入设置页是否已经为通知权限弹过系统对话框（防反复骚扰） */
    private var postNotifyAsked = false

    /** 「答题统计」行：显示「答对 X · 答错 Y」，点击清零 */
    private var statRowValue: TextView? = null

    /** 「系统开发者选项」行：DEVELOPMENT_SETTINGS_ENABLED 的状态值 */
    private var devOptionsValue: TextView? = null

    /** 「USB / 网络调试」行：ADB_ENABLED 的状态值 */
    private var adbEnabledValue: TextView? = null

    /** 分机型引导文案：未开启时给路径，已开启时给下一步 */
    private var devGuideView: TextView? = null

    /** 状态页「检查更新」行的值：显示当前版本 / 有新版本 / 下载进度 */
    private var updateValue: TextView? = null

    // ---------------- 功能页 ----------------
    private var guardSwitch: ToggleSwitch? = null
    private var intervalValue: TextView? = null
    // ---------------- 出题范围页 ----------------
    private val subjectSwitches = HashMap<String, ToggleSwitch>()
    private var gradeLowValue: TextView? = null
    private var gradeHighValue: TextView? = null
    private var rangeInfoValue: TextView? = null
    private var quizInfoValue: TextView? = null
    private var bankUpdateValue: TextView? = null
    private var studySwitch: ToggleSwitch? = null

    // ---------------- 答题记录页 ----------------
    private var statsView: TextView? = null
    private var logView: TextView? = null

    private lateinit var detector: WatchDetector
    private val handler = Handler(Looper.getMainLooper())
    private val refreshTask = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 1000L)
        }
    }

    /**
     * 离开本应用一律先「解锁 + 申请外部界面豁免」。
     *
     * 设置页里有十几处跳转：系统设置、无障碍、用量访问、悬浮窗、设备管理员、电池优化、
     * 通知监听、安装器……任何一个在 Lock Task 生效时都会被系统直接挡掉（点了没反应），
     * 或者被守护服务重新弹出来的答题页盖住。这里在跳转入口统一处理，
     * 避免以后新增入口再漏掉一处。
     */
    private fun unlockForExternal(holdMs: Long = 180_000L) {
        try {
            KioskLock.exit(this)
        } catch (t: Throwable) {
            Log.w(TAG, "解锁失败: ${t.message}")
        }
        ExternalUi.hold(holdMs)
    }

    override fun startActivity(intent: Intent) {
        unlockForExternal()
        super.startActivity(intent)
    }

    override fun startActivity(intent: Intent, options: Bundle?) {
        unlockForExternal()
        super.startActivity(intent, options)
    }

    override fun startActivityForResult(intent: Intent, requestCode: Int) {
        unlockForExternal()
        super.startActivityForResult(intent, requestCode)
    }

    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        unlockForExternal()
        super.startActivityForResult(intent, requestCode, options)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        detector = WatchDetector(this)
        RunLog.init(this)
        // 改造项 ⑧：家长会话 120s 内复用，验证过一次就不要再反复拦 PIN
        if (PinStore.isParentSessionValid(this)) showSettings() else showPinGate()
    }

    /** 设置页与答题页同一套等比缩放，字号跟随屏幕宽度 */
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.kmika.tvquiz.core.UiScale.wrap(newBase))
    }

    override fun onStart() {
        super.onStart()
        liveCount++
        launching = false
    }

    override fun onResume() {
        super.onResume()
        // 权限自动化：家长一进设置页就先把「程序能自己做的」再做一遍（持 WRITE_SECURE_SETTINGS 时
        // 才生效，否则静默返回）。先补写再刷新，本页显示的才是补写之后的真实状态。
        try {
            PermissionHealer.ensureNotificationListener(this, "进入设置页")
        } catch (t: Throwable) {
            Log.w(TAG, "补写通知监听失败: ${t.message}")
        }
        if (::pageHost.isInitialized) refreshStatus()
        handler.post(refreshTask)
        if (::detector.isInitialized) maybeRequestNotificationPermission()
    }

    override fun onPause() {
        handler.removeCallbacks(refreshTask)
        super.onPause()
    }

    override fun onStop() {
        liveCount = (liveCount - 1).coerceAtLeast(0)
        super.onStop()
    }

    override fun onDestroy() {
        // 兜底：绝不让「拉起中」标记变成幽灵，把守护服务永久冻住
        launching = false
        super.onDestroy()
    }

    // ------------------------------------------------------------------ PIN 门禁

    private fun showPinGate() {
        pinGateShowing = true
        val pad = PinPadView(this)
        pad.onVerified = { showSettings() }
        pad.onCancel = { finish() }
        setContentView(pad)
        pad.requestPinFocus()
    }

    // ------------------------------------------------------------------ 页面骨架

    private fun showSettings() {
        pinGateShowing = false
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_root)
            setPadding(dp(64), dp(32), dp(64), dp(26))
        }

        val title = TextView(this).apply {
            text = "家长设置"
            setTextColor(compatColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            textViewBold(this)
        }
        root.addView(title, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(4) })

        val hint = TextView(this).apply {
            text = "左右键切选项卡｜上下键浏览本页｜OK 开关"
            setTextColor(compatColor(R.color.text_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        root.addView(hint, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(14) })

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in TAB_TITLES.indices) {
            val tv = TextView(this).apply {
                text = TAB_TITLES[i]
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                textViewBold(this)
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setPadding(dp(8), dp(7), dp(8), dp(7))
                setOnClickListener {
                    switchTab(i)
                    // 触摸点击后焦点会悬空（选项卡在触摸模式下拿不到焦点），
                    // 这时按方向键，系统焦点搜索会把焦点送给第一个选项卡并顺带切页。
                    // 所以点击完直接把焦点送进本页第一行。
                    pageHost.post { firstPageFocusable()?.requestFocus() }
                }
                // 左右键在选项卡上直接切换：走本 View 的 key 监听最稳，
                // 不依赖 Activity.onKeyDown（遥控器事件可能被焦点搜索先吃掉）
                setOnKeyListener { _, keyCode, event ->
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            // 方向键的 ACTION_DOWN 会被系统焦点搜索吃掉，只有 UP 能到这里，按 UP 切页
                            if (event.action == KeyEvent.ACTION_UP) {
                                val step = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                                val next = (i + step + TAB_TITLES.size) % TAB_TITLES.size
                                // 焦点落到新选项卡会触发 onFocusChange -> switchTab
                                tabViews[next].requestFocus()
                                if (tabIndex != next) switchTab(next)
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            // 选项卡按「下」直接进本页第一行内容。
                            // 不显式处理会走系统焦点搜索：某些机型/页面上它找不到
                            // ScrollView 里的子 View，焦点会绕回别的选项卡，
                            // 造成「按一下下键就跳页」的错乱，屏幕外的行永远滚不到。
                            if (event.action == KeyEvent.ACTION_UP) {
                                val target = firstPageFocusable()
                                if (target != null) {
                                    // 同一按键的系统焦点搜索可能晚一拍把焦点抢走，延后一帧落焦更稳
                                    pageHost.post {
                                        pageScroll.scrollTo(0, 0)
                                        target.requestFocus()
                                    }
                                }
                            }
                            true
                        }
                        else -> false
                    }
                }
                setOnFocusChangeListener { _, hasFocus ->
                    // 焦点滑到哪个选项卡就显示哪一页，像手机上的 Tab 一样跟手
                    if (hasFocus) {
                        styleTab(i)
                        // 焦点落在选项卡上就切页，并把焦点留在选项卡，
                        // 这样连续按左右键可以一路切过去，不会被页面内容抢走焦点
                        if (tabIndex != i) switchTab(i, moveFocusToTab = true)
                    } else {
                        styleTab(i)
                    }
                }
            }
            tabRow.addView(tv, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { rightMargin = if (i < TAB_TITLES.size - 1) dp(12) else 0 })
            tabViews.add(tv)
        }
        root.addView(tabRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        pageScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }
        // 页内容容器自己接管上下键焦点：系统默认只在可视区里找下一个可聚焦 View，
        // 长页面（出题范围页的英语/题库行）会给不出目标，焦点落到选项卡上并顺带切页。
        pageHost = PageStack(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        pageScroll.addView(pageHost, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(pageScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // 右下角固定「返回答题页」：全页唯一出口，四个选项卡里都不再放这一项
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        backButton = TextView(this).apply {
            text = "返回答题页"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            textViewBold(this)
            gravity = Gravity.CENTER
            setPadding(dp(34), dp(12), dp(34), dp(12))
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setOnClickListener { backToQuizPage() }
            setOnFocusChangeListener { view, hasFocus -> styleBackButton(view as TextView, hasFocus) }
            // 页内上下键被 PageStack 吃掉，出口在滚动区之外：自己把上键还给页尾行
            setOnKeyListener { _, code, ev ->
                if (code == KeyEvent.KEYCODE_DPAD_UP && ev.action == KeyEvent.ACTION_DOWN) {
                    val rows = pageRows()
                    if (rows.isNotEmpty()) {
                        rows.last().requestFocus()
                        return@setOnKeyListener true
                    }
                }
                false
            }
            styleBackButton(this, false)
        }
        footer.addView(backButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(footer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        setContentView(root)
        switchTab(TAB_STATUS)
        refreshStatus()
    }

    /**
     * 「返回答题页」出口。
     *
     * 守护开着：直接 finish 回到栈里的做题页；
     * 守护被关掉：关闭那一刻做题页已被守护服务收窗（避免孩子还被锁在题里），
     * 此时只 finish 会直接掉回电视桌面，家长看着像「应用被关掉」。
     * 因此这里显式拉起主界面，由它展示「守护已关闭」静态页。
     */
    private fun backToQuizPage() {
        Log.i(TAG, "backToQuizPage enabled=${com.kmika.tvquiz.core.Settings.enabled}")
        // 守护开着时也有可能没有做题页可回：MainActivity 是「弹一下题」的入口，
        // 家长进设置时它往往已按「答完即收窗」被 finish，只 finish 设置页会直接掉回电视桌面，
        // 家长看到的就是「点返回答题页，应用没了」。这里统一显式拉起主界面（singleTask 会复用实例）：
        // 守护开着就重新出题并上锁，守护关了就让主界面显示「守护已关闭」静态页。
        startActivity(
            android.content.Intent(this, MainActivity::class.java).addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        )
        finish()
    }

    private fun styleBackButton(tv: TextView, hasFocus: Boolean) {
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            // 聚焦底色用更深的 focus_bg：亮青底配白字在电视上看不清
            setColor(compatColor(if (hasFocus) R.color.focus_bg else R.color.bg_card))
            setStroke(dp(if (hasFocus) 3 else 2), compatColor(R.color.accent))
        }
        tv.setTextColor(compatColor(if (hasFocus) R.color.text_focus else R.color.accent))
    }

    /** 切换选项卡。只重建页面内容区，选项卡本身与焦点不重建 */
    private fun switchTab(index: Int, moveFocusToTab: Boolean = false) {
        saveTabFocus()
        tabIndex = index
        for (i in tabViews.indices) styleTab(i)

        pageHost.removeAllViews()
        switchRowOf.clear()
        switchAction.clear()
        statusCard = null
        progressView = null
        bootAutostartValue = null
        permUsageValue = null
        permAccessValue = null
        permDeepHealValue = null
        permNotifyValue = null
        permAdminValue = null
        permOwnerValue = null
        permOverlayValue = null
        permBatteryValue = null
        permPostNotifyValue = null
        devOptionsValue = null
        adbEnabledValue = null
        devGuideView = null
        updateValue = null
        guardSwitch = null
        subjectSwitches.clear()
        intervalValue = null
        gradeLowValue = null
        gradeHighValue = null
        rangeInfoValue = null
        quizInfoValue = null
        bankUpdateValue = null
        studySwitch = null
        statsView = null
        logView = null
        runLogView = null

        when (index) {
            TAB_STATUS -> buildStatusPage()
            TAB_FUNC -> buildFuncPage()
            TAB_RANGE -> buildRangePage()
            TAB_LOG -> buildLogPage()
            else -> buildRecordPage()
        }
        pageScroll.scrollTo(0, 0)

        if (moveFocusToTab) {
            tabViews.getOrNull(index)?.requestFocus()
        }
        refreshStatus()
    }

    private fun styleTab(i: Int) {
        val tv = tabViews.getOrNull(i) ?: return
        val selected = i == tabIndex
        val focused = tv.hasFocus()
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            // 选中态用深底 focus_bg + 亮描边：原来 accent_dim 偏亮，白字压在电视上发糊
            setColor(compatColor(if (selected) R.color.focus_bg else R.color.bg_card))
            when {
                focused && selected -> {
                    setStroke(dp(3), compatColor(R.color.accent))
                }
                focused -> {
                    setStroke(dp(3), compatColor(R.color.accent_pressed))
                }
                selected -> {
                    setStroke(dp(2), compatColor(R.color.accent))
                }
                else -> {
                    setStroke(dp(1), compatColor(R.color.bg_card_light))
                }
            }
        }
        tv.setTextColor(
            compatColor(if (selected) R.color.text_focus else R.color.text_secondary)
        )
    }

    private fun saveTabFocus() {
        val focused = currentFocus ?: return
        val rows = focusableChildren()
        val idx = rows.indexOfFirst { it === focused || isAncestorOf(it, focused) }
        if (idx >= 0) tabFocusRow[tabIndex] = idx
    }

    private fun isAncestorOf(candidate: View, child: View): Boolean {
        var p: View? = child
        while (p != null) {
            if (p === candidate) return true
            p = p.parent as? View
        }
        return false
    }

    /**
     * 设置页内容容器：自己接管上下键的焦点搜索。
     *
     * 系统 FocusFinder 只在「当前可见区域」里挑目标，屏幕外的行（出题范围页的
     * 英语开关、题库/更新题库行）它给不出结果，就把焦点交回选项卡，顺带把页面
     * 切走——家长看到的是「按一下下键莫名跳回状态页」。这里按子 View 顺序前进/
     * 后退，目标行拿到焦点后 ScrollView 会自己把它滚进视野。
     */
    private inner class PageStack(context: android.content.Context) : LinearLayout(context) {
        /**
         * 页内上下键一律在这里拦掉。
         *
         * 页内的行类型很多（开关行、按钮行、区块标题、正文块），逐个挂 key 监听容易漏；
         * 而且只要有一个 View 没挡，系统 FocusFinder 就会接手，把焦点甩回选项卡并切页。
         * 在容器入口统一处理，任何页、任何行都不会再漏。
         */
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN || event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                val f = findFocus()
                if (f != null && handleVerticalKey(f, event.keyCode, event.action)) return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun focusSearch(focused: View?, direction: Int): View? {
            if ((direction == View.FOCUS_DOWN || direction == View.FOCUS_UP) && focused != null) {
                val rows = (0 until childCount)
                    .map { getChildAt(it) }
                    .filter { it.isFocusable && it.visibility == View.VISIBLE }
                val idx = rows.indexOfFirst { it === focused || isAncestorOf(it, focused) }
                if (idx >= 0) {
                    val next = if (direction == View.FOCUS_DOWN) rows.getOrNull(idx + 1)
                    else rows.getOrNull(idx - 1)
                    // 到头就停在原地，绝不把焦点交回选项卡
                    return next ?: focused
                }
            }
            return super.focusSearch(focused, direction)
        }
    }

    /** 本页所有可聚焦的行，按视觉顺序（上下键就按这个顺序走） */
    private fun pageRows(): List<View> {
        if (!::pageHost.isInitialized) return emptyList()
        return (0 until pageHost.childCount)
            .map { pageHost.getChildAt(it) }
            .filter { it.isFocusable && it.visibility == View.VISIBLE }
    }

    /**
     * 行内上下键：由行自己吃掉，绝不交给系统焦点搜索。
     *
     * 系统在行上按上下键时会重新做一次 FocusFinder，而它只在「当前可见区域」里找
     * 目标：屏幕外的行看不见，就顺手把焦点塞回选项卡，选项卡的 onFocusChange 立刻
     * 切页——家长看到的就是「按一下下键莫名跳回状态页」，出题范围页的英语、更新题库
     * 这几行永远够不到。这里按行顺序自己走，落焦后 ScrollView 会自动滚进视野。
     */
    private fun handleVerticalKey(from: View, keyCode: Int, action: Int): Boolean {
        if (keyCode != KeyEvent.KEYCODE_DPAD_DOWN && keyCode != KeyEvent.KEYCODE_DPAD_UP) return false
        val rows = pageRows()
        var idx = rows.indexOfFirst { it === from || isAncestorOf(it, from) }
        if (idx < 0) {
            // 焦点可能落在页内的非行节点（区块标题、说明文字）上，此时按「垂直中心最近」
            // 定位当前所在行，避免按键交给系统 FocusFinder 后被甩回选项卡或原地不动。
            val fromLoc = IntArray(2).also { from.getLocationOnScreen(it) }
            val fromCenter = fromLoc[1] + from.height / 2
            var best = -1
            var bestDist = Int.MAX_VALUE
            rows.forEachIndexed { i, row ->
                val loc = IntArray(2).also { row.getLocationOnScreen(it) }
                val center = loc[1] + row.height / 2
                val dist = kotlin.math.abs(center - fromCenter)
                if (dist < bestDist) {
                    bestDist = dist
                    best = i
                }
            }
            if (best < 0) return false
            idx = best
        }
        // 只管按下那一刻，抬起时吞掉，避免一次按键走过两行
        if (action != KeyEvent.ACTION_DOWN) return true
        val target = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) rows.getOrNull(idx + 1)
        else rows.getOrNull(idx - 1)
        if (target == null) {
            // 页尾再按下键：落到右下角出口（否则遥控器永远够不到「返回答题页」）
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (::backButton.isInitialized && backButton.isFocusable && backButton.visibility == View.VISIBLE) {
                    val ok = backButton.requestFocus()
                    Log.i(TAG, "nav down->footer ok=$ok")
                } else {
                    Log.i(TAG, "nav down->footer skipped init=${::backButton.isInitialized}")
                }
                return true
            }
            // 页首再按上键：回选项卡（和原来一致）
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                val tab = tabViews.getOrNull(tabIndex)
                Log.i(TAG, "nav up->tab idx=$tabIndex tab=$tab")
                currentFocus?.clearFocus()
                val got = tab?.requestFocus() ?: false
                Log.i(TAG, "nav up->tab got=$got foc=${currentFocus?.javaClass?.simpleName}")
            }
            return true
        }
        target?.requestFocus()
        // 目标行可能刚被重建/滚出可视区，requestFocus 拿不到焦点时别把按键吞掉不办事：
        // 向下就顺势落到右下角出口，向上就停在原地（仍由本页接管，不交回选项卡）
        if (target != null && target.isFocused) return true
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
            ::backButton.isInitialized && backButton.isFocusable && backButton.visibility == View.VISIBLE
        ) {
            backButton.requestFocus()
            Log.i(TAG, "nav down->footer (target unfocusable)")
        }
        return true
    }

    /** 本页第一个可聚焦的行（区块标题也算），供选项卡「下键」落焦 */
    private fun firstPageFocusable(): View? {
        if (!::pageHost.isInitialized) return null
        // 优先找真正的功能行（行/开关），区块标题只是兜底：
        // 标题只在 pageHost 里排第一个时才用到，避免落在不可操作的标题上。
        for (i in 0 until pageHost.childCount) {
            val v = pageHost.getChildAt(i)
            if (v.isFocusable && v.isClickable) return v
        }
        for (i in 0 until pageHost.childCount) {
            val v = pageHost.getChildAt(i)
            if (v.isFocusable) return v
        }
        return null
    }

    private fun focusableChildren(): List<View> {
        if (!::pageHost.isInitialized) return emptyList()
        return (0 until pageHost.childCount)
            .map { pageHost.getChildAt(it) }
            .filter { it.isFocusable && it.isClickable }
    }

    private fun restoreTabFocus() {
        val rows = focusableChildren()
        if (rows.isEmpty()) return
        rows[tabFocusRow[tabIndex].coerceIn(0, rows.size - 1)].requestFocus()
    }

    private fun isInPageHost(v: View): Boolean {
        if (!::pageHost.isInitialized) return false
        var p: View? = v
        while (p != null) {
            if (p === pageHost) return true
            p = p.parent as? View
        }
        return false
    }

    /** 当前焦点所在的开关行（焦点可能落在行本身或其子 View 上） */
    private fun switchOfFocused(v: View?): ToggleSwitch? {
        if (!::pageHost.isInitialized) return null
        var p: View? = v
        while (p != null && p !== pageHost) {
            switchRowOf[p]?.let { return it }
            p = p.parent as? View
        }
        return null
    }

    // ------------------------------------------------------------------ 状态页

    private fun buildStatusPage() {
        pageHost.addView(sectionTitle("运行状态"))

        statusCard = TextView(this).apply {
            setBackgroundResource(R.drawable.bg_card)
            setTextColor(compatColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            textViewBold(this)
            setPadding(dp(26), dp(10), dp(26), dp(10))
        }
        pageHost.addView(statusCard, fullWidthLp(topMargin = dp(2)))

        // 状态详情压缩到 5 行以内，给「运行日志」留出首屏位置
        progressView = bodyText().apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        pageHost.addView(progressView, fullWidthLp(topMargin = dp(8)))

        pageHost.addView(sectionTitle("开机自启"))
        // 这一行是用来区分故障归因的：没有任何记录 = ROM 压根没派发开机广播（要去系统里开自启动）；
        // 有记录但「服务未起来」= 广播收到了但系统拒了后台启动
        bootAutostartValue = addRow("开机自启", bootAutostartText(), null).value
        pageHost.addView(
            bodyText().apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTextColor(compatColor(R.color.text_secondary))
                setPadding(dp(20), dp(8), dp(20), dp(8))
                text = "提示：部分电视（含腾讯OS）默认禁止第三方应用自启动，" +
                    "需要到 设置 → 应用管理 / 账户与安全 里，把「电视小卫士」的" +
                    "「自启动 / 开机启动」允许打开，否则断电重启后系统不会拉起守护。"
            },
            fullWidthLp(topMargin = dp(2))
        )

        pageHost.addView(sectionTitle("权限自检"))
        // 三档口径写在区块顶部，家长一眼能看出「还要不要自己动手」
        pageHost.addView(
            bodyText().apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTextColor(compatColor(R.color.text_secondary))
                setPadding(dp(20), dp(6), dp(20), dp(10))
                text = "三档说明：" +
                    "「自动完成」= 程序已在后台自己做完，不用家长动手；" +
                    "「需一次点击」= 点这一行，在系统页面/弹窗上确认一次；" +
                    "「需 adb」= 只能用电脑执行一次下方「一键命令」。"
            },
            fullWidthLp(topMargin = dp(2))
        )
        permUsageValue = addRow("使用情况权限", "推荐开启", ::requestUsagePermission).value
        // 1.0.9：ROM 拦截开机自启时，这条通道是唯一能把守护叫起来的路径
        permAccessValue = addRow("无障碍守护通道", "", ::requestAccessibility).value
        // 1.0.11：把电脑端的三条 adb 授权命令内化进 App，家长不用记命令、不用敲错包名
        // 权限自动化的唯一 adb 出口：全量命令都收在这一次复制里
        addRow("复制一键命令（全量授权）", "复制到剪贴板", ::copyAccessibilityGrantCommands)

        // 改造项 ②：深度自愈（可选）。多授一条 WRITE_SECURE_SETTINGS 后，
        // 无障碍开关被 ROM / 清理软件写坏时本应用能自己补回，不必家长再找电脑。
        permDeepHealValue = addRow("深度自愈（可选）", "", ::showDeepHealDialog).value

        // 改造项 ⑥：通知监听复活通道（只在回调里拉起守护，不读取任何通知内容）
        // 已持 WRITE_SECURE_SETTINGS 时由程序自动写 enabled_notification_listeners，无需家长再点
        permNotifyValue = addRow("通知监听复活（可选）", "", ::openNotificationListenerSettings).value

        // 改造项 ⑩：设备管理员，抬高「被孩子直接卸载」的门槛
        permAdminValue = addRow("防卸载（设备管理员）", "", ::toggleDeviceAdmin).value

        // 根本方案：设备所有者 + Lock Task，由系统层禁用 HOME，不再靠后台拉回
        permOwnerValue = addRow("设备所有者（锁 HOME）", "", ::showDeviceOwnerDialog).value
        pageHost.addView(
            bodyText().apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTextColor(compatColor(R.color.text_secondary))
                setPadding(dp(20), dp(6), dp(20), dp(10))
                text = "设为设备所有者后，答题中按 HOME 会被系统直接忽略（不再依赖后台拉回，最可靠）。\n" +
                    "点上一行可复制命令，在电脑上执行：\n" +
                    KioskLock.adbCommand(this@SettingsActivity) + "\n" +
                    "需先移除电视上的所有账户；若提示已存在账户而失败，需恢复出厂后重装再执行。\n" +
                    "注意：家长退出设置后，守护仍把桌面视为继续看电视，约 2 秒会重新弹题并上锁。\n" +
                    "要让孩子正常用桌面，请关闭「守护开关」；这是守护策略，不是设备所有者锁死。"
            },
            fullWidthLp(topMargin = dp(2))
        )

        // 改造项 ⑦：后台弹题豁免（悬浮窗权限）三源探测结果，点按可重新探测并跳转系统开关页
        permOverlayValue = addRow("后台弹题豁免（悬浮窗权限）", "", ::onOverlayRowClick).value

        // 电池优化白名单：Intent 一跳即可申请，不必家长自己去系统菜单里找
        permBatteryValue = addRow("电池优化白名单", "", ::requestBatteryWhitelist).value

        // 通知运行时权限（Android 13+）：进入本页时已自动发起，这里留一个手动补发的入口
        permPostNotifyValue = addRow("通知权限（弹窗提醒）", "", ::requestPostNotificationNow).value

        pageHost.addView(
            bodyText().apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTextColor(compatColor(R.color.text_secondary))
                setPadding(dp(20), dp(8), dp(20), dp(8))
                text = "强烈建议开启：电视的自启动管理会拦截开机广播，导致重启后守护不运行。" +
                    "开启后系统每次开机都会主动拉起本应用，且本服务不读取、不记录屏幕内容。"
            },
            fullWidthLp(topMargin = dp(2))
        )
        pageHost.addView(
            bodyText().apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTextColor(compatColor(R.color.text_secondary))
                setPadding(dp(20), dp(8), dp(20), dp(8))
                text = "小米 / 红米电视手动开启路径：设置 → 更多设置 → 无障碍 → " +
                    "已下载的服务（部分机型显示为「已安装的服务」）→ 电视小卫士 → 打开开关。" +
                    "其他品牌：设置 → 辅助功能 / 无障碍 → 已下载的服务 → 电视小卫士。"
            },
            fullWidthLp(topMargin = dp(2))
        )
        pageHost.addView(
            bodyText().apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTextColor(compatColor(R.color.text_secondary))
                setPadding(dp(20), dp(8), dp(20), dp(8))
                text = "系统里找不到入口时走电脑端：电视打开「网络调试 / ADB 调试」，" +
                    "电脑与电视连同一局域网后点上方「复制一键授权命令」，" +
                    "粘贴到 Windows PowerShell 或 Mac/Linux 终端执行一次（两条选一条）。" +
                    "执行完回到本页会自动校验状态。"
            },
            fullWidthLp(topMargin = dp(2))
        )

        // 1.0.20：电脑端授权命令依赖电视开 ADB，所以先把「开发者选项 / ADB 开关」的现状摊开
        pageHost.addView(sectionTitle("开发者选项（调试通道）"))
        devOptionsValue = addRow("系统开发者选项", "", ::openDeveloperSettings).value
        adbEnabledValue = addRow("USB / 网络调试（ADB）", "", ::openDeveloperSettings).value
        addRow("系统构建类型", Build.TYPE ?: "未知", null)
        devGuideView = bodyText().apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(compatColor(R.color.text_secondary))
            setPadding(dp(20), dp(8), dp(20), dp(8))
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        pageHost.addView(devGuideView, fullWidthLp(topMargin = dp(2)))

        pageHost.addView(sectionTitle("快捷操作"))
        addRow("立即测试弹窗", "", ::testPopup)

        pageHost.addView(sectionTitle("版本更新（Gitee 分发）"))
        addRow("当前版本", "v${UpdateManager.currentVersionName}（${UpdateManager.currentVersionCode}）", null)
        updateValue = addRow("检查更新", updateValueText(), ::manualCheckUpdate).value
        addRow("自动检查", if (Settings.updateAutoCheck) "开" else "关", ::toggleAutoCheck)
    }

    /**
     * 「开机自启」一行的值。
     *
     * 有记录：显示最后一条自启广播的 action + 多久之前，并标出服务是否真的起来了；
     * 无记录：说明开机广播一次都没进来过 —— 这是 ROM 拦截的典型特征。
     */
    private fun bootAutostartText(): String {
        if (!Settings.hasBootBroadcast()) return "未收到过（疑似被系统拦截自启动）"
        val at = Settings.lastBootBroadcastAt
        val ago = (System.currentTimeMillis() - at) / 60000L
        val whenText = when {
            ago <= 0L -> "刚刚"
            ago < 60L -> "${ago} 分钟前"
            ago < 1440L -> "${ago / 60} 小时前"
            else -> "${ago / 1440} 天前"
        }
        val action = BootReceiver.shortAction(Settings.lastBootBroadcastAction)
        val launch = if (Settings.lastBootLaunchOk) "服务已拉起" else "服务启动被拒"
        // 1.0.9：区分「本次开机没收到」和「以前收到过」——
        // 前者说明 ROM 这次把自启拦了（或本次是断电重启后第一次点进来）
        if (Settings.lastBootBroadcastAt < App.bootStartedAt()) {
            return "本次开机未收到（上次 $action / $whenText）"
        }
        return "已收到 $action / $whenText（$launch）"
    }

    /** 状态页更新行的值文案 */
    private fun updateValueText(): String {
        val info = UpdateManager.pending
        return if (info != null) "可更新 v${info.versionName}" else "点按检查"
    }

    private fun refreshUpdateValue(text: String? = null) {
        updateValue?.text = text ?: updateValueText()
    }

    private fun toggleAutoCheck() {
        Settings.updateAutoCheck = !Settings.updateAutoCheck
        toast(if (Settings.updateAutoCheck) "启动时会自动检查新版本" else "已关闭自动检查")
        switchTab(TAB_STATUS)
    }

    /** 家长手动检查：忽略 6 小时间隔，扫描到新版本弹更新说明 */
    private fun manualCheckUpdate() {
        if (UpdateManager.downloading) {
            toast("正在下载安装包，请稍候")
            return
        }
        refreshUpdateValue("检查中…")
        UpdateManager.check(force = true) { result ->
            when (result) {
                is UpdateManager.Result.Newer -> {
                    refreshUpdateValue()
                    showUpdateDialog(result.info)
                }

                UpdateManager.Result.Latest -> {
                    refreshUpdateValue("已是最新版")
                    toast("已是最新版本 v${UpdateManager.currentVersionName}")
                }

                is UpdateManager.Result.Failed -> {
                    refreshUpdateValue("检查失败")
                    toast(result.message)
                }
            }
        }
    }

    /** 新版本说明弹窗：下载安装 / 稍后 */
    private fun showUpdateDialog(info: UpdateManager.UpdateInfo) {
        val lines = StringBuilder()
        lines.append("新版本：v${info.versionName}（${info.versionCode}）\n")
        lines.append("当前版本：v${UpdateManager.currentVersionName}（${UpdateManager.currentVersionCode}）\n")
        if (info.sizeBytes > 0) {
            lines.append("安装包：${"%.1f".format(info.sizeBytes / 1024.0 / 1024.0)} MB\n")
        }
        if (info.changelog.isNotBlank()) {
            lines.append("\n更新内容：\n").append(info.changelog)
        }
        if (info.force) lines.append("\n\n本次为必装更新。")

        val dlg = AlertDialog.Builder(this)
            .setTitle("发现新版本")
            .setMessage(lines.toString())
            .setPositiveButton("下载并安装", null)
            .setNegativeButton("稍后", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dlg.dismiss()
                startDownload(info)
            }
        }
        dlg.show()
    }

    private fun startDownload(info: UpdateManager.UpdateInfo) {
        refreshUpdateValue("下载中 0%")
        toast("开始下载 v${info.versionName}")
        UpdateManager.downloadAndInstall(
            this,
            info,
            onProgress = { pct ->
                if (pct >= 0) refreshUpdateValue("下载中 $pct%")
            },
            onState = { msg ->
                refreshUpdateValue()
                toast(msg)
            }
        )
    }


    /** 日志页：家长排查用，进来就能看到最近 30 行，无需滚动 */
    private fun buildLogPage() {
        // 默认关：平时不写文件，避免日志长期占电视存储；排查时这里打开
        addSwitchRow("记录运行日志（默认关）", Settings.runLogEnabled) { on -> applyRunLog(on) }
        pageHost.addView(sectionTitle("运行日志（最近 30 行）"))
        // 按钮放在日志正文之前：正文可能占满整屏，按钮必须在首屏可点到
        addRow("刷新日志", "", ::refreshRunLog)
        addRow("清空日志", "", ::clearRunLog)
        runLogView = bodyText().apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(compatColor(R.color.text_secondary))
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(22), dp(14), dp(22), dp(14))
        }
        pageHost.addView(runLogView, fullWidthLp(topMargin = dp(6)))
        runLogView?.text = RunLog.recent(30)
    }

    /**
     * 运行日志总开关。关着时不写文件（初始化还会删掉历史文件），
     * 避免真机长期运行把存储吃掉。
     */
    private fun applyRunLog(on: Boolean): Boolean {
        Settings.runLogEnabled = on
        if (on) {
            RunLog.init(this)
            RunLog.add("Setting", "家长开启了运行日志")
            toast("运行日志已开启（最多保留 128KB）")
        } else {
            RunLog.clear()
            toast("运行日志已关闭，历史日志已删除")
        }
        runLogView?.text = RunLog.recent(30)
        return true
    }

    private fun refreshRunLog() {
        runLogView?.text = RunLog.recent(30)
        toast("日志已刷新")
    }

    private fun refreshStatus() {
        val enabled = Settings.enabled
        val state = StateStore.load()

        statusCard?.let { card ->
            val headline = if (enabled && GuardService.isRunning) "● 守护中" else "○ 未启动"
            card.text = headline
            card.setTextColor(
                compatColor(if (enabled && GuardService.isRunning) R.color.accent else R.color.text_secondary)
            )
        }

        progressView?.let { view ->
            val sb = StringBuilder()
            sb.append("弹窗间隔：").append(intervalLabel())
            sb.append("\n本轮已观看：").append(minutes(state.watchAccumMs))
                .append(" / ").append(minutes(Settings.activeIntervalMs()))
            sb.append("\n观看判定：").append(detector.modeLabel())
            // 真机排查用：前台包名 + 最近一次计时判定结论
            sb.append("\n当前前台：").append(detector.statusLabel())
            sb.append("\n出题范围：").append(rangeLabel())
            if (state.pending) {
                sb.append("\n有一道题等待作答（断电重启后会原题重现）")
            }
            view.text = sb.toString()
        }

        // 心跳：守护 tick 最后一次存活时间。超过 2 分钟没动，说明服务已被电视 ROM 回收
        val beat = GuardKeeper.persistedTickAt(this)
        val beatText = if (beat <= 0L) {
            "无记录（守护还没跑过）"
        } else {
            val ago = (System.currentTimeMillis() - beat) / 1000
            when {
                ago < 10 -> "${ago} 秒前（守护活跃）"
                ago < 150 -> "${ago} 秒前"
                else -> "${ago} 秒前（已停止，将在 1 分钟内自动拉起）"
            }
        }
        progressView?.append("\n守护心跳：$beatText")
        // 题库是后台加载的，慢机型上开机头一两秒还没就绪，这里如实显示，别让人以为题库丢了
        progressView?.append(
            "\n题库：" + (
                when {
                    QuestionBank.isReady() -> "${QuestionBank.size()} 题（加载耗时 ${QuestionBank.loadCostMs()}ms）"
                    QuestionBank.isLoading() -> "加载中…"
                    else -> "未加载"
                }
                )
        )
        progressView?.append("\n版本：" + appVersion())

        bootAutostartValue?.text = withTier(bootAutostartText(), TIER_TAP)

        runLogView?.text = RunLog.recent(30)

        // 每条都带上「自动完成 / 需一次点击 / 需 adb」三档标注：
        // 家长只需要扫一眼有没有出现「需 adb」，就知道还要不要找电脑。
        // 标注跟随真实状态：已经生效的一律「自动完成」（不用家长动手），
        // 只有还没生效的才提示「需一次点击 / 需 adb」，否则会给家长虚假的待办项。
        val usageOk = detector.hasUsageAccess()
        permUsageValue?.text = withTier(
            if (usageOk) "已开启" else "未开启",
            if (usageOk) TIER_AUTO else TIER_TAP
        )
        val a11yOk = accessibilityServiceEnabled()
        permAccessValue?.text = withTier(
            if (a11yOk) "已开启" else "未开启（重要）",
            when {
                a11yOk -> TIER_AUTO
                // 持 WRITE_SECURE_SETTINGS 时程序可自己写回无障碍列表
                deepHealGranted() -> TIER_AUTO
                else -> TIER_TAP
            }
        )
        // 改造项 ②⑥⑦⑩：新增的四条能力状态（都是可选项，不开启只影响自愈强度）
        permDeepHealValue?.text = withTier(
            deepHealStatusText(),
            if (deepHealGranted()) TIER_AUTO else TIER_ADB
        )
        // 通知监听：已授 WRITE_SECURE_SETTINGS 时程序会自己写回 enabled_notification_listeners，
        // 所以这一项在深度自愈开启后就降级为「自动完成」，家长不用再点
        val notifyOk = notifyListenerEnabled()
        permNotifyValue?.text = withTier(
            if (notifyOk) "已开启" else "未开启（可选）",
            when {
                notifyOk -> TIER_AUTO
                deepHealGranted() -> TIER_AUTO
                else -> TIER_ADB
            }
        )
        val adminOk = deviceAdminActive()
        permAdminValue?.text = withTier(adminStatusText(), if (adminOk) TIER_AUTO else TIER_TAP)

        // 设备所有者：真正生效的那一档，已激活时答题中 HOME 由系统层吞掉
        val ownerOk = KioskLock.isDeviceOwner(this)
        permOwnerValue?.text = withTier(
            if (ownerOk) {
                if (Settings.kioskEnabled) "已激活（答题中按 HOME 无反应）"
                else "已激活，但「锁 HOME」开关关闭（按 HOME 仍可能回桌面）"
            } else "未激活（仍靠后台拉回，HOME 可能回桌面）",
            if (ownerOk) TIER_AUTO else TIER_ADB
        )
        val overlayOk = OverlayAccess.canDraw(this)
        // 非设备所有者时，悬浮窗权限是「必需项」而不是可选项：Android 10+ 会拦掉
        // 后台拉起答题页的 startActivity（BAL_BLOCK，静默无异常），HOME 后守护形同虚设。
        val overlayRequired = !ownerOk
        // 守护服务确认过「答题页被系统拦掉」才提示，避免把偶发时序问题当成故障吓家长
        val balBlockedRecently = GuardService.balBlockedAt > 0L &&
            System.currentTimeMillis() - GuardService.balBlockedAt < 24 * 60 * 60 * 1000L
        permOverlayValue?.text = when {
            overlayOk -> withTier(OverlayAccess.describe(this), TIER_AUTO)
            overlayRequired && balBlockedRecently ->
                withTier("未开启（必需！已检测到按 HOME 拉回被系统拦截）", TIER_TAP)
            overlayRequired ->
                withTier("未开启（必需：未激活设备所有者时，按 HOME 无法拉回答题页）", TIER_TAP)
            else -> withTier(OverlayAccess.describe(this), TIER_TAP)
        }
        val batteryOk = batteryWhitelisted()
        permBatteryValue?.text = withTier(
            if (batteryOk) "已加入白名单" else "未加入（会后台休眠）",
            if (batteryOk) TIER_AUTO else TIER_TAP
        )
        val postNotifyOk = postNotificationsGranted()
        permPostNotifyValue?.text = withTier(
            if (postNotifyOk) "已允许" else "未允许（Android 13+ 才有）",
            if (postNotifyOk) TIER_AUTO else TIER_TAP
        )
        // 每秒自检时顺带同步统计：家长在别的页面答题，回来数字也是新的
        statRowValue?.text = statsSummary()

        // 开发者选项 / ADB 由系统设置实时读写，家长在系统里改完返回本页即自动刷新
        val dev = devOptionsEnabled()
        val adb = adbEnabled()
        devOptionsValue?.text = devStatusText(dev)
        adbEnabledValue?.text = devStatusText(adb)
        devGuideView?.text = devGuideText(dev, adb)
    }

    // ------------------------------------------------------------ 开发者选项

    /**
     * 读 Settings.Global 的开关值。
     *
     * 返回 null = 读取失败（个别 ROM 对这两个 key 做了访问限制，会抛 SecurityException），
     * 一律当「未知」展示，绝不能凭异常猜测成「已开启」误导家长。
     */
    private fun readGlobalFlag(key: String): Int? = try {
        SysSettings.Global.getInt(contentResolver, key, -1)
    } catch (t: Throwable) {
        Log.w(TAG, "读取 $key 失败: ${t.message}")
        null
    }

    /** DEVELOPMENT_SETTINGS_ENABLED：1 已开启 / 0 未开启 / -1 系统未写入（视同未开启）/ null 未知 */
    private fun devOptionsEnabled(): Int? = readGlobalFlag(SysSettings.Global.DEVELOPMENT_SETTINGS_ENABLED)

    /** ADB_ENABLED：同上；取不到时返回 null */
    private fun adbEnabled(): Int? = readGlobalFlag(SysSettings.Global.ADB_ENABLED)

    private fun devStatusText(v: Int?): String = when (v) {
        null -> "未知"
        1 -> "已开启"
        else -> "未开启"
    }

    /**
     * 分机型引导文案。
     *
     * 未开启：给该机型「连点 7 次 + 开发者选项位置」的具体路径；
     * 已开启但 ADB 关着：指向开发者选项里的调试开关；
     * ADB 也开了：直接指向「复制一键授权命令」，不再让家长白折腾。
     */
    private fun devGuideText(dev: Int?, adb: Int?): String {
        val sb = StringBuilder()
        if (dev != 1) {
            sb.append("当前未开启开发者模式。")
            if (isXiaomiFamily()) {
                sb.append("小米 / 红米电视：设置 → 关于 → 产品型号，用遥控连续点击 7 次（看到「已处于开发者模式」即可）；")
                sb.append("再回 设置 → 更多设置 → 开发者选项，打开「USB 调试」与「网络调试 / ADB 调试」。")
                sb.append("若「开发者选项」里没有 ADB 开关，去 设置 → 账号与安全 打开「ADB 调试」。")
            } else {
                sb.append("通用 Android TV：设置 → 关于（或 设备偏好设置 → 关于）→ 版本号 / 内部版本号，连续点击 7 次；")
                sb.append("返回 设置 → 系统 → 开发者选项（部分机型在 设置 → 设备偏好设置 → 开发者选项），")
                sb.append("打开「USB 调试」与「网络调试 / ADB 调试」。华为智慧屏：设置 → 关于 → 版本号连点 7 次。")
                sb.append("找不到入口时，可点上方「系统开发者选项」直接跳转系统设置页。")
            }
        } else {
            sb.append("开发者选项已开启（构建类型 ${Build.TYPE ?: "未知"}）。")
            if (adb == 1) {
                sb.append("ADB 调试也已开启，可直接点上方「复制一键授权命令」，")
                sb.append("在电脑上粘贴到 PowerShell 或终端执行一次，即可完成无障碍通道授权。")
            } else if (adb == 0) {
                sb.append("但 ADB 调试仍关闭：请到 设置 → 开发者选项 打开「USB 调试 / 网络调试」，")
                sb.append("开启后再用电脑执行授权命令；小米机型还需在 设置 → 账号与安全 打开「ADB 调试」。")
            } else {
                sb.append("未能读到 ADB 开关状态（系统可能限制了读取）：请到 设置 → 开发者选项 手动确认")
                sb.append("「USB 调试 / 网络调试」是否打开。")
            }
        }
        return sb.toString()
    }

    /**
     * 跳转系统的开发者选项页。
     *
     * 优先 ACTION_APPLICATION_DEVELOPMENT_SETTINGS（直达开发者选项）；
     * 部分电视把这个 Activity 裁掉了，会抛 ActivityNotFoundException，此时退回 ACTION_SETTINGS 总设置页。
     */
    private fun openDeveloperSettings() {
        SettingsGuard.grantEntry("开发者选项")
        try {
            startActivity(Intent(SysSettings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            return
        } catch (e: android.content.ActivityNotFoundException) {
            Log.w(TAG, "无开发者选项页: ${e.message}")
        } catch (t: Throwable) {
            Log.w(TAG, "打开开发者选项失败: ${t.message}")
            toast("无法打开开发者选项页，请手动进入系统设置")
            return
        }
        try {
            startActivity(Intent(SysSettings.ACTION_SETTINGS))
            toast("本机没有独立的开发者选项页，已打开系统设置，请按上方路径手动进入")
        } catch (t: Throwable) {
            Log.w(TAG, "连系统设置都打不开: ${t.message}")
            toast("请手动打开电视的系统设置，按上方路径开启开发者选项")
        }
    }

    /**
     * 无障碍守护通道是否已启用。
     *
     * 直接问 AccessibilityManager 当前生效的服务列表，而不是读偏好 ——
     * 家长可能在系统设置里关掉，偏好不会同步。
     */
    /**
     * 无障碍是否已生效：优先看 AccessibilityManager 的已绑定服务列表；
     * 部分电视/模拟器上服务已写进 secure 设置但系统还没绑定（或绑定延迟），
     * 此时再回读 enabled_accessibility_services 兜底，避免把「其实已经开了」显示成未开启。
     */
    private fun accessibilityServiceEnabled(): Boolean {
        val bound = try {
            val am = getSystemService(ACCESSIBILITY_SERVICE) as android.view.accessibility.AccessibilityManager
            am.getEnabledAccessibilityServiceList(
                android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            ).any { it.resolveInfo?.serviceInfo?.packageName == packageName }
        } catch (t: Throwable) {
            Log.w(TAG, "读取无障碍服务状态失败: ${t.message}")
            false
        }
        if (bound) return true
        return try {
            val raw = android.provider.Settings.Secure.getString(
                contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val enabled = try {
                android.provider.Settings.Secure.getInt(
                    contentResolver, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED
                ) == 1
            } catch (t: Throwable) {
                true
            }
            enabled && raw.split(':').any {
                it.trim().equals(accessibilityComponent(), ignoreCase = true)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "回读无障碍设置失败: ${t.message}")
            false
        }
    }

    /** 本应用无障碍服务的完整组件名（写 enabled_accessibility_services 必须用「包名/全类名」）。 */
    private fun accessibilityComponent(): String =
        "$packageName/${packageName}.service.GuardAccessibilityService"

    /** 小米系（含红米 / POCO）的无障碍入口与原生不同，文案要分开给。 */
    private fun isXiaomiFamily(): Boolean {
        val brand = (Build.BRAND ?: "").lowercase(Locale.ROOT)
        val maker = (Build.MANUFACTURER ?: "").lowercase(Locale.ROOT)
        return brand.contains("xiaomi") || brand.contains("redmi") ||
            brand.contains("poco") || maker.contains("xiaomi")
    }

    /** 当前设备该走哪条路径打开无障碍，统一从这里出，避免多份文案互相打架。 */
    private fun accessibilityPathHint(): String = if (isXiaomiFamily()) {
        "小米/红米电视：设置 → 更多设置 → 无障碍 → 已下载的服务（或「已安装的服务」）" +
            "→ 电视小卫士 → 打开开关"
    } else {
        "请到 设置 → 辅助功能 / 无障碍 → 已下载的服务 → 电视小卫士 → 打开开关"
    }

    /**
     * 一键授权的 PowerShell 脚本（Windows 电脑执行）。
     *
     * 原来要家长手敲三条 adb 命令，现在由 App 直接给出可粘贴版本；
     * 关键改动是「不覆盖原有服务」：先读回当前 enabled_accessibility_services，
     * 只有本服务不在其中时才追加，否则会把其他已开的辅助服务一起关掉。
     */
    private fun adbPowerShellScript(): String {
        val comp = accessibilityComponent()
        return listOf(
            "\$adb = \"adb\"",
            "\$comp = \"$comp\"",
            "\$cur = ((& \$adb shell settings get secure enabled_accessibility_services) | Out-String).Trim()",
            "if (\$cur -eq \"null\" -or \$cur -eq \"\") { \$new = \$comp }",
            "elseif (\$cur -notlike \"*\$comp*\") { \$new = \"\$(\$cur):\$comp\" }",
            "else { \$new = \$cur }",
            "& \$adb shell settings put secure enabled_accessibility_services \"\$new\"",
            "& \$adb shell settings put secure accessibility_enabled 1",
            "& \$adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow",
            // 改造项 ②：一并授予深度自愈所需的签名级权限（无此权限时 PermissionHealer 静默跳过）
            "& \$adb shell pm grant $packageName ${PermissionHealer.PERM_WRITE_SECURE_SETTINGS}",
            // 权限自动化全量：使用情况访问、通知监听、设备管理员、电池白名单
            "& \$adb shell appops set $packageName GET_USAGE_STATS allow",
            "& \$adb shell cmd notification allow_listener ${notificationListenerComponent()}",
            // 设备管理员：已激活时 dpm 会报错，这里容错不中断后续命令
            "& \$adb shell dpm set-active-admin $packageName/${GuardDeviceAdmin::class.java.name} 2>&1 | Out-Null",
            "& \$adb shell dumpsys deviceidle whitelist +$packageName 2>&1 | Out-Null",
            // 通知运行时权限（Android 13+ 才有该权限名，低版本会报未知权限，忽略即可）
            "& \$adb shell pm grant $packageName android.permission.POST_NOTIFICATIONS 2>&1 | Out-Null",
            "Write-Host \"全量授权已下发，回到电视上的电视小卫士，权限自检应全部变为已开启\""
        ).joinToString("\r\n")
    }

    /** 一键授权的 bash / macOS 终端版本，逻辑与 PowerShell 版完全一致。 */
    private fun adbBashScript(): String {
        val comp = accessibilityComponent()
        return listOf(
            "COMP=$comp",
            "CUR=\$(adb shell settings get secure enabled_accessibility_services | tr -d '\\r')",
            "[ \"\$CUR\" = \"null\" ] && CUR=\"\"",
            "case \"\$CUR\" in *$packageName*) NEW=\"\$CUR\" ;; \"\") NEW=\"\$COMP\" ;; " +
                "*) NEW=\"\$CUR:\$COMP\" ;; esac",
            "adb shell settings put secure enabled_accessibility_services \"\$NEW\"",
            "adb shell settings put secure accessibility_enabled 1",
            "adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow",
            // 改造项 ②：授予深度自愈所需权限（无障碍被 ROM 清掉后可由 App 自己补回）
            "adb shell pm grant $packageName ${PermissionHealer.PERM_WRITE_SECURE_SETTINGS}",
            // 权限自动化全量：使用情况访问、通知监听、设备管理员、电池白名单
            "adb shell appops set $packageName GET_USAGE_STATS allow",
            "adb shell cmd notification allow_listener ${notificationListenerComponent()}",
            // 已激活设备管理员时 dpm 会返回错误码，|| true 保证不中断后续命令
            "adb shell dpm set-active-admin $packageName/${GuardDeviceAdmin::class.java.name} >/dev/null 2>&1 || true",
            "adb shell dumpsys deviceidle whitelist +$packageName >/dev/null 2>&1 || true",
            // 通知运行时权限（Android 13+ 才有该权限名，低版本报未知权限，忽略即可）
            "adb shell pm grant $packageName android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true",
            "echo 全量授权已下发，回到电视上的电视小卫士，权限自检应全部变为已开启"
        ).joinToString("\n")
    }

    /** 通知监听组件名（包名/全类名），与 GuardRevivalListener 的 manifest 声明保持一致 */
    private fun notificationListenerComponent(): String =
        "$packageName/${GuardRevivalListener::class.java.name}"

    /**
     * 「复制一键命令（全量授权）」：两套脚本一起进剪贴板，家长在电脑端二选一粘贴执行。
     *
     * 覆盖了所有**普通应用没有申请入口、只能靠 adb 一次搞定**的项：
     * 无障碍服务、悬浮窗 appops、WRITE_SECURE_SETTINGS、使用情况访问、
     * 通知监听、设备管理员、电池优化白名单、通知运行时权限。
     * 执行一次之后，后续的开关维护（被 ROM 清掉再补回）都由 PermissionHealer 自己做，
     * 家长不用再碰电脑 —— 这也是设置页只保留这一条复制入口的原因。
     */
    private fun copyAccessibilityGrantCommands() {
        val text = buildString {
            append("===== Windows PowerShell（电脑端执行）=====\n")
            append(adbPowerShellScript())
            append("\n\n===== macOS / Linux 终端（bash）=====\n")
            append(adbBashScript())
            append("\n\n※ 前置条件：电视已开启「网络调试 / ADB 调试」，")
            append("电脑与电视在同一局域网，先执行 adb connect <电视IP>:5555。\n")
            append("※ 两段脚本只需执行其中一段，已内置去重：不会覆盖其他无障碍服务与通知监听。\n")
            append("※ 执行后回到本页会自动重新校验，所有「需 adb」项应变为已开启（自动维护）。")
        }
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("电视小卫士_一键全量授权", text))
            toast("已复制：粘贴到电脑 PowerShell 或终端执行一次即可")
        } catch (t: Throwable) {
            Log.w(TAG, "复制一键命令失败: ${t.message}")
            toast("复制失败，请检查系统是否限制了剪贴板访问")
        }
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "-"
    } catch (t: Throwable) {
        "-"
    }

    private fun clearRunLog() {
        RunLog.clear()
        runLogView?.text = RunLog.recent(30)
        toast("运行日志已清空")
    }

    // ------------------------------------------------------------------ 功能页

    private fun buildFuncPage() {
        pageHost.addView(sectionTitle("守护"))

        guardSwitch = addSwitchRow("守护开关", Settings.enabled) { on -> applyGuard(on) }
        intervalValue = addRow("弹窗间隔", intervalLabel(), ::cycleInterval).value

        // 锁 HOME（设备所有者 + Lock Task）：1.0.24 在部分真机上出现"锁态下 OK 无反应"，
        // 因此默认关、由家长按设备情况手动开；开关关闭时完全退化回后台拉回链路。
        addSwitchRow("锁 HOME（需设备所有者，默认关）", Settings.kioskEnabled) { on -> applyKiosk(on) }

        // 学霸模式：打开后不按间隔，孩子在观看就一直连续出题；退出通道在答题页右下角
        studySwitch = addSwitchRow("学霸模式", Settings.studyMode) { on -> applyStudyMode(on) }

        pageHost.addView(sectionTitle("家长操作"))
        addRow("修改家长 PIN", PinStore.displayText(), ::changePin)

        val tipRow = addRow("提示语", Settings.tipTitle.ifBlank { "默认：看电视前先答一道题" }, null)
        tipRow.root.setOnClickListener {
            toast("提示语在题库配置里设置，这里只做展示")
        }

        // 答题统计：与答题页提示卡底部同一份数据（stat_correct / stat_wrong，跨重启保留）。
        // 家长点一下即清零，孩子侧下次判题时提示卡会自动刷新成 0。
        statRowValue = addRow("答题统计", statsSummary(), ::clearQuizStats).value

        addRow("重置统计与答题记录", "", ::resetStats)
    }

    /** 家长页「答题统计」一行展示的文本 */
    private fun statsSummary(): String {
        val correct = Settings.stat("stat_correct")
        val wrong = Settings.stat("stat_wrong")
        return "答题 ${correct + wrong} 次 · 答对 $correct · 答错 $wrong"
    }

    /**
     * 只清答对/答错计数（不动答题明细、不清分级统计），家长看完想重新开始计数时用。
     */
    private fun clearQuizStats() {
        AlertDialog.Builder(this)
            .setTitle("清零答对/答错计数？")
            .setMessage("清零后答题页提示卡底部的「答对 X · 答错 Y」会从 0 重新累计。答题明细不受影响。")
            .setPositiveButton("清零") { _, _ ->
                Settings.clearQuizStats()
                statRowValue?.text = statsSummary()
                toast("答对/答错计数已清零")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------------ 出题范围页

    /** 出题范围独立成页：年级区间（下限~上限）+ 学科开关 + 题库概况与更新，避免挤在功能页里 */
    private fun buildRangePage() {
        pageHost.addView(sectionTitle("年级范围"))

        gradeLowValue = addRow("起始年级", gradeLowLabel(), ::cycleGradeLow, ::adjustGradeLow).value
        gradeHighValue = addRow("结束年级", gradeHighLabel(), ::cycleGradeHigh, ::adjustGradeHigh).value
        rangeInfoValue = addRow("出题范围", rangeLabel(), null).value

        pageHost.addView(sectionTitle("学科范围"))
        // 小学 3 科 + 初中 6 科，从统一常量生成，新增学科只需改 Settings.ALL_SUBJECTS
        val subjectLabels = mapOf(
            Settings.SUBJECT_CHINESE to "语文", Settings.SUBJECT_MATH to "数学",
            Settings.SUBJECT_ENGLISH to "英语", Settings.SUBJECT_PHYSICS to "物理",
            Settings.SUBJECT_CHEMISTRY to "化学", Settings.SUBJECT_BIOLOGY to "生物",
            Settings.SUBJECT_HISTORY to "历史", Settings.SUBJECT_GEOGRAPHY to "地理",
            Settings.SUBJECT_POLITICS to "道法"
        )
        for (sub in Settings.ALL_SUBJECTS) {
            subjectSwitches[sub] = addSwitchRow(subjectLabels[sub] ?: sub,
                Settings.isSubjectEnabled(sub)) { on -> applySubject(sub, on) }
        }

        pageHost.addView(sectionTitle("题库"))
        quizInfoValue = addRow("题库", quizInfoText(), null).value
        addRow("更新题库", "从远程下载并替换本地题库", ::manualUpdateBank)
        bankUpdateValue = addRow(
            "上次更新",
            Settings.lastBankUpdateText.ifBlank { "尚未手动更新" },
            null
        ).value
        refreshRangeRows()
    }

    private fun quizInfoText(): String {
        if (!QuestionBank.isReady()) return "题库加载中…（首次进入需解析内置题库）"
        val src = if (Settings.bankSource == "remote") "远程" else "内置"
        val ver = Settings.localBankVersion
        val verText = if (ver <= 0) "" else " v$ver"
        return "${src}题库$verText｜全库 ${QuestionBank.size()} 题"
    }

    /** 家长手动更新题库：从远程仓库下载并替换本地题库 */
    private fun manualUpdateBank() {
        if (QuestionBank.isUpdating()) {
            toast("正在更新中，请稍候…")
            return
        }
        if (Settings.remoteUrl.isBlank()) {
            toast("未配置题库仓库地址，无法更新")
            return
        }
        toast("开始从远程更新题库…")
        bankUpdateValue?.text = "更新中…"
        QuestionBank.updateFromRemote(this) { r ->
            toast(r.message)
            bankUpdateValue?.text = Settings.lastBankUpdateText.ifBlank { r.message }
            refreshRangeRows()
        }
    }

    private fun applyKiosk(on: Boolean): Boolean {
        Settings.kioskEnabled = on
        when {
            !on -> toast("已关闭：答题中不再锁 HOME，恢复后台拉回")
            !KioskLock.isDeviceOwner(this) -> toast("已开启，但当前不是设备所有者：实际不会上锁")
            else -> toast("已开启：下一轮答题时由系统禁用 HOME")
        }
        refreshStatus()
        return true
    }

    private fun applyGuard(on: Boolean): Boolean {
        if (!on) {
            Settings.enabled = false
            GuardService.stop(this)
            toast(getString(R.string.toast_stopped))
            refreshStatus()
            return true
        }
        Settings.enabled = true
        GuardService.start(this)
        toast(getString(R.string.toast_started))
        refreshStatus()
        promptOverlayRequiredIfNeeded()
        return true
    }

    /**
     * 开启守护后当场检查后台启动豁免。
     *
     * 非设备所有者 + 无悬浮窗权限时，Android 10+ 会静默拦掉「HOME 后拉回答题页」，
     * 家长看到的是「守护开着但孩子一按 HOME 就停在桌面」，且 App 没有任何报错。
     * 所以不能只把这一项列在权限清单里等家长自己发现，开守护时就要把人送到授权页。
     */
    private fun promptOverlayRequiredIfNeeded() {
        if (KioskLock.isDeviceOwner(this) || OverlayAccess.canDraw(this)) return
        AlertDialog.Builder(this)
            .setTitle("还差一步：授予悬浮窗权限")
            .setMessage(
                "本机未激活设备所有者，必须授予「悬浮窗权限」，答题页才能从后台被拉回来。\n\n" +
                    "不授予的后果：孩子按一下 HOME 就停在桌面，守护静默失效" +
                    "（Android 10+ 的后台启动限制，App 自身无法绕过）。\n\n" +
                    "授权后设置页会显示「后台弹题豁免」已开启。"
            )
            .setPositiveButton("去授权") { _, _ ->
                try {
                    SettingsGuard.grantEntry("悬浮窗豁免")
                    startActivity(
                        Intent(
                            SysSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (t: Throwable) {
                    toast("本机没有悬浮窗授权页，请用 adb 命令授权")
                }
            }
            .setNeutralButton("复制 adb 命令") { _, _ ->
                copyText(
                    "电视小卫士_悬浮窗豁免命令",
                    "adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow"
                )
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun applySubject(subject: String, on: Boolean): Boolean {
        if (!on && Settings.enabledSubjects().size <= 1) {
            toast("至少要保留一科")
            return false
        }
        Settings.setSubjectEnabled(subject, on)
        return true
    }

    // ------------------------------------------------------------------ 答题记录页

    private fun buildRecordPage() {
        pageHost.addView(sectionTitle("总览"))
        statsView = bodyText()
        pageHost.addView(statsView, fullWidthLp(topMargin = dp(4)))

        pageHost.addView(sectionTitle("最近答题"))
        logView = bodyText()
        pageHost.addView(logView, fullWidthLp(topMargin = dp(4)))
        refreshRecords()
    }

    private fun refreshRecords() {
        statsView?.let { view ->
            val sb = StringBuilder()
            sb.append("累计弹窗 ").append(Settings.stat("stat_popups")).append(" 次")
            sb.append("\n答对 ").append(Settings.stat("stat_correct"))
                .append("｜答错 ").append(Settings.stat("stat_wrong"))
            sb.append("\n总正确率 ").append(Settings.correctRate()).append("%")
            val played = Settings.ALL_GRADES.filter { Settings.gradeCorrectRate(it) >= 0 }
            if (played.isEmpty()) {
                sb.append("\n分年级正确率：暂无数据")
            } else {
                sb.append("\n分年级正确率：")
                sb.append(
                    played.joinToString("｜") {
                        "${Settings.gradeName(it)} ${Settings.gradeCorrectRate(it)}%"
                    }
                )
            }
            sb.append("\n断电重启 ").append(Settings.stat("stat_powercut"))
                .append(" 次｜家长解除 ").append(Settings.stat("stat_unlock")).append(" 次")
            view.text = sb.toString()
        }

        logView?.let { view ->
            // 电视一屏能放的条数有限：只取最近 8 条，多出来的用一行提示交代，
            // 免得家长得靠上下键在长列表里翻。
            val recent = Settings.recentAnswers(RECENT_LIMIT)
            val total = Settings.recentAnswers(RECENT_LIMIT + 100).size
            view.text = if (recent.isEmpty()) {
                "还没有答题记录。\n孩子答完第一道题后，这里会带上时间、学科、年级和对错。"
            } else {
                val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                val lines = recent.joinToString("\n") { e ->
                    val sub = when (e.subject) {
                        Settings.SUBJECT_CHINESE -> "语文"
                        Settings.SUBJECT_MATH -> "数学"
                        Settings.SUBJECT_ENGLISH -> "英语"
                        else -> e.subject
                    }
                    val mark = if (e.correct) "答对" else "答错"
                    "${fmt.format(Date(e.time))}  $sub·${e.grade}年级  $mark"
                }
                if (total > RECENT_LIMIT) "$lines\n……仅显示最近 $RECENT_LIMIT 条（共 $total 条）" else lines
            }
        }
    }

    // ------------------------------------------------------------------ 行的构建

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(compatColor(R.color.text_dim))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        textViewBold(this)
        setPadding(dp(4), dp(6), dp(4), dp(2))
        // 电视上没有触摸滚动：这些区块标题必须进焦点序列，
        // 否则方向键只能从选项卡直接跳到「返回答题页」，屏幕外的内容永远滚不到
        isFocusable = true
        isFocusableInTouchMode = true
        setOnFocusChangeListener { v, hasFocus ->
            (v as TextView).setTextColor(
                compatColor(if (hasFocus) R.color.accent else R.color.text_dim)
            )
        }
    }

    private fun bodyText(): TextView = TextView(this).apply {
        setBackgroundResource(R.drawable.bg_card)
        setTextColor(compatColor(R.color.text_secondary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
        setPadding(dp(24), dp(16), dp(24), dp(16))
        setLineSpacing(dp(6).toFloat(), 1f)
        // 同 sectionTitle：电视端靠焦点移动来带动 ScrollView 滚动，正文块也要可聚焦
        isFocusable = true
        isFocusableInTouchMode = true
    }

    /**
     * 追加一行「标签 + 值」。
     * OK 触发 [action]（循环切换）；声明 [onAdjust] 的行左右键按 -1/+1 精调；action 为空则纯展示。
     */
    private fun addRow(
        label: String,
        value: String,
        action: (() -> Unit)?,
        onAdjust: ((Int) -> Unit)? = null
    ): Row {
        val valueView = TextView(this).apply {
            text = value
            setTextColor(compatColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            gravity = Gravity.END
            maxLines = 1
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_button)
            setPadding(dp(28), dp(6), dp(28), dp(6))
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setOnClickListener { action?.invoke() }
            // 年级这类「下限/上限」用左右键微调最顺手：只有声明了 onAdjust 的行才吃左右键，
            // 其余纯展示行左右键不作处理（也绝不切选项卡，避免误跳页）。
            setOnKeyListener { view, keyCode, event ->
                if (handleVerticalKey(view, keyCode, event.action)) return@setOnKeyListener true
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val adjust = onAdjust
                        if (adjust == null) {
                            false
                        } else {
                            if (event.action == KeyEvent.ACTION_UP) {
                                adjust(if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                            }
                            true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        // 本页最上面那一行按上键回到选项卡，避免焦点在页内绕圈上不去
                        if (event.action == KeyEvent.ACTION_UP && view === firstPageFocusable()) {
                            tabViews.getOrNull(tabIndex)?.requestFocus()
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
        }

        val labelView = TextView(this).apply {
            text = label
            setTextColor(compatColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(labelView)
        row.addView(valueView)

        // 聚焦时行背景切到更深的 focus_bg：值字原为 accent，与底色同色系会发糊；
        // 选中时标签与值统一切成纯白，失焦再各自回到原色。
        row.setOnFocusChangeListener { _, hasFocus ->
            labelView.setTextColor(
                compatColor(if (hasFocus) R.color.text_focus else R.color.text_primary)
            )
            valueView.setTextColor(
                compatColor(if (hasFocus) R.color.text_focus else R.color.accent)
            )
        }

        pageHost.addView(row, fullWidthLp(topMargin = dp(8)))
        return Row(row, valueView)
    }

    /**
     * 追加一个「左右滑」开关行。
     *
     * [onChange] 返回 false 表示这次切换不被接受（例如只剩最后一科），
     * 开关会自动滑回原位，页面其余部分完全不动。
     */
    private fun addSwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Boolean): ToggleSwitch {
        val sw = ToggleSwitch(this).apply { setChecked(checked, animate = false) }

        fun switchTo(target: Boolean) {
            if (sw.isChecked == target) return
            val old = sw.isChecked
            sw.setChecked(target, animate = true)
            val accepted: Boolean = onChange(target)
            if (!accepted) sw.setChecked(old, animate = true)
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_button)
            setPadding(dp(28), dp(6), dp(28), dp(6))
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setOnClickListener { switchTo(!sw.isChecked) }
            // 左右键滑动：右键推到开、左键拨回关；事件在本行消费掉，不会误切选项卡
            setOnKeyListener { view, keyCode, event ->
                if (handleVerticalKey(view, keyCode, event.action)) return@setOnKeyListener true
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    // ACTION_DOWN 被系统焦点搜索吃掉，只处理 UP，避免一次按键切两次
                    if (event.action == KeyEvent.ACTION_UP) {
                        switchTo(keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
                    }
                    true
                } else {
                    false
                }
            }
        }

        // 登记到 Activity 侧：Activity.onKeyDown 兜底（个别机型事件先到 Activity）
        switchRowOf[row] = sw
        switchAction[sw] = { target -> switchTo(target) }

        val labelView = TextView(this).apply {
            text = label
            setTextColor(compatColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(labelView)
        row.addView(sw)

        // 聚焦时标签提亮到纯白，配合更深的 focus_bg 保证电视上看得清
        row.setOnFocusChangeListener { _, hasFocus ->
            labelView.setTextColor(
                compatColor(if (hasFocus) R.color.text_focus else R.color.text_primary)
            )
        }

        pageHost.addView(row, fullWidthLp(topMargin = dp(8)))
        return sw
    }

    private fun fullWidthLp(topMargin: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { this.topMargin = topMargin }

    // ------------------------------------------------------------------ 按键路由

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // PIN 门禁页（或设置页视图尚未建好）：方向键交给 PIN 面板自己做焦点移动，
        // 绝不能走下面的设置页路由——那里的 pageHost/tabViews 还没初始化。
        if (pinGateShowing || !::pageHost.isInitialized) {
            return super.onKeyDown(keyCode, event)
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            val focused = currentFocus
            // 开关行优先：左右键滑动开关，不切选项卡
            val switch = switchOfFocused(focused)
            if (switch != null) {
                val target = keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                switchAction[switch]?.invoke(target)
                return true
            }
            if (focused != null && tabViews.contains(focused)) {
                val step = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                val next = (tabIndex + step + tabViews.size) % tabViews.size
                // 焦点落到新选项卡会触发 onFocusChange -> switchTab，视觉上跟手
                tabViews[next].requestFocus()
                return true
            }
            // 页内行不再用左右键切选项卡：纯展示行的左右键交给系统（无动作），
            // 年级行则由行自己的 key 监听吃掉做 ±1 微调。
        }
        // 上下键：屏幕外还有内容时先滚一屏，再交给系统做焦点搜索。
        // 电视端的焦点搜索只在可视区里找目标，页面一长（出题范围页的英语/题库行）
        // 就找不到下一行，焦点绕回选项卡并顺带切页，家长看到的是「按下键莫名跳回状态页」。
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            val focused = currentFocus
            if (focused != null && isAncestorOf(pageHost, focused)) {
                val down = keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                val rows = focusableChildren()
                val edge = if (down) rows.lastOrNull() else rows.firstOrNull()
                val canScroll = pageScroll.canScrollVertically(if (down) 1 else -1)
                // 已经在边界且没得可滚：吃掉按键，别让焦点绕回选项卡把页面切走
                if (!canScroll && edge != null && isAncestorOf(edge, focused)) return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ 守护与权限

    private fun testPopup() {
        // 测试弹窗不依赖守护开关，先确保服务活着
        GuardService.start(this)
        startService(
            Intent(this, GuardService::class.java).setAction(GuardService.ACTION_TICK_NOW)
        )
    }

    private fun requestUsagePermission() {
        SettingsGuard.grantEntry("使用情况访问")
        try {
            startActivityForResult(Intent(SysSettings.ACTION_USAGE_ACCESS_SETTINGS), REQ_USAGE)
        } catch (t: Throwable) {
            Log.w(TAG, "无法打开使用情况设置: ${t.message}")
            toast("请到系统设置里手动开启使用情况访问")
        }
    }

    /**
     * 打开系统「无障碍」设置，让家长手动开启守护通道。
     *
     * 这是 ROM 拦截自启后唯一可靠的启动路径，所以要给出足够引导：
     * 部分电视的无障碍入口藏在「设置 → 辅助功能 / 更多设置」里，
     * 直接 startActivity 失败时退化成提示文案，避免点了没反应。
     */
    private fun requestAccessibility() {
        if (accessibilityServiceEnabled()) {
            toast("无障碍守护通道已开启，无需重复设置")
            return
        }
        // 已持 WRITE_SECURE_SETTINGS 时不必让家长翻系统菜单：自愈闸直接把自己写进无障碍列表
        if (deepHealGranted()) {
            try {
                PermissionHealer.heal(this, "设置页手动触发")
            } catch (t: Throwable) {
                Log.w(TAG, "程序补开无障碍失败: ${t.message}")
            }
            refreshStatus()
            if (accessibilityServiceEnabled()) {
                toast("已由程序自动开启无障碍通道，无需手动操作")
                return
            }
        }
        try {
            SettingsGuard.grantEntry("无障碍设置")
            startActivityForResult(Intent(SysSettings.ACTION_ACCESSIBILITY_SETTINGS), REQ_ACCESS)
        } catch (t: Throwable) {
            Log.w(TAG, "无法打开无障碍设置: ${t.message}")
            // 部分电视把无障碍入口裁掉了，直接 startActivity 会抛异常：给出本机对应的具体路径
            toast(accessibilityPathHint())
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        // 每次进页只弹一次：家长已经拒绝过就别反复骚扰，需要时点「通知权限」行手动补发
        if (postNotifyAsked) return
        postNotifyAsked = true
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_USAGE) refreshStatus()
        if (requestCode == REQ_BATTERY) {
            refreshStatus()
            // 系统对话框确认后立刻回读一次：部分 ROM 落库有几十毫秒延迟，稍后再补一次
            handler.postDelayed({
                if (isFinishing || isDestroyed) return@postDelayed
                refreshStatus()
                if (batteryWhitelisted()) {
                    toast("已加入电池优化白名单，后台不会再被休眠")
                } else {
                    toast("未加入白名单，可执行一键命令里的 dumpsys deviceidle whitelist")
                }
            }, 400L)
        }
        if (requestCode == REQ_ACCESS) {
            refreshStatus()
            // 部分 ROM 的系统设置页会早于开关真正落库就返回，稍后再校验一次并给出明确结论，
            // 免得家长以为开了、其实没生效（开机自愈也就没生效）
            handler.postDelayed({
                if (isFinishing || isDestroyed) return@postDelayed
                refreshStatus()
                if (accessibilityServiceEnabled()) {
                    toast("无障碍守护通道已开启，开机自愈生效")
                } else {
                    toast("未检测到已开启，请再确认一次：" + accessibilityPathHint())
                }
            }, ACCESS_RECHECK_DELAY_MS)
        }
    }

    // ------------------------------------------------------------------ 答题配置

    private fun cycleInterval() {
        val current = Settings.intervalMs
        val next = INTERVALS.firstOrNull { it > current } ?: INTERVALS.first()
        Settings.intervalMs = next
        val s = StateStore.load()
        if (s.watchAccumMs > Settings.intervalMs) {
            s.watchAccumMs = 0L
            StateStore.save(s)
        }
        // 就地改这一行的值，不重建页面
        intervalValue?.text = intervalLabel()
        refreshStatus()
    }

    private fun intervalLabel(): String {
        val ms = Settings.intervalMs
        return if (ms < 60_000L) "${ms / 1000} 秒" else "${ms / 60000} 分钟"
    }

    /** 起始年级行：括号里标出该区间题量，方便家长判断难度是否合适 */
    private fun gradeLowLabel(): String {
        val lo = Settings.minGrade
        if (!QuestionBank.isReady()) return Settings.gradeName(lo) + "（题库加载中）"
        return Settings.gradeName(lo) + "（区间内 " +
            QuestionBank.countInRange(Settings.minGrade, Settings.mainGrade) + " 题）"
    }

    /** 结束年级行 */
    private fun gradeHighLabel(): String {
        val hi = Settings.mainGrade
        if (!QuestionBank.isReady()) return Settings.gradeName(hi) + "（题库加载中）"
        return Settings.gradeName(hi) + "（区间内 " +
            QuestionBank.countInRange(Settings.minGrade, Settings.mainGrade) + " 题）"
    }

    /** 出题范围文案：一年级~三年级 */
    private fun rangeLabel(): String = Settings.gradeRangeName()

    /** 区间一变，三行文案全部重算 */
    private fun refreshRangeRows() {
        gradeLowValue?.text = gradeLowLabel()
        gradeHighValue?.text = gradeHighLabel()
        rangeInfoValue?.text = rangeLabel()
        quizInfoValue?.text = quizInfoText()
    }

    /** 起始年级左右键微调：夹在 [最小年级, 结束年级] 之间，不循环 */
    private fun adjustGradeLow(delta: Int) {
        val lo = Settings.minGrade
        val hi = Settings.mainGrade
        val next = (lo + delta).coerceIn(Settings.ALL_GRADES.first(), hi)
        if (next == lo) {
            toast("起始年级已到边界（${Settings.gradeName(lo)}）")
            return
        }
        Settings.setGradeRange(next, hi)
        afterGradeChanged("起始年级设为${Settings.gradeName(next)}")
    }

    /** 结束年级左右键微调：夹在 [起始年级, 最大年级] 之间，不循环 */
    private fun adjustGradeHigh(delta: Int) {
        val lo = Settings.minGrade
        val hi = Settings.mainGrade
        val next = (hi + delta).coerceIn(lo, Settings.ALL_GRADES.last())
        if (next == hi) {
            toast("结束年级已到边界（${Settings.gradeName(hi)}）")
            return
        }
        Settings.setGradeRange(lo, next)
        afterGradeChanged("结束年级设为${Settings.gradeName(next)}")
    }

    /** 起始年级：1..上限 依次循环 */
    private fun cycleGradeLow() {
        val lo = Settings.minGrade
        val hi = Settings.mainGrade
        val next = if (lo >= hi) Settings.ALL_GRADES.first() else lo + 1
        Settings.setGradeRange(next, hi)
        afterGradeChanged("起始年级设为${Settings.gradeName(next)}")
    }

    /** 结束年级：起始..6 依次循环 */
    private fun cycleGradeHigh() {
        val lo = Settings.minGrade
        val hi = Settings.mainGrade
        val next = if (hi >= Settings.ALL_GRADES.last()) lo else hi + 1
        Settings.setGradeRange(lo, next)
        afterGradeChanged("结束年级设为${Settings.gradeName(next)}")
    }

    /** 换年级后重新开始一轮去重，避免残留旧年级的答题记录 */
    private fun afterGradeChanged(msg: String) {
        runCatching {
            val st = StateStore.load()
            st.askedIds.clear()
            StateStore.save(st)
        }
        QuizEngine.reseedByGrade()
        val extra = if (!QuestionBank.isReady()) "（题库加载中）"
        else "，区间内 ${QuestionBank.countInRange(Settings.minGrade, Settings.mainGrade)} 题"
        toast("$msg$extra，出题范围 ${rangeLabel()}")
        refreshRangeRows()
        refreshStatus()
    }

    private fun applyStudyMode(on: Boolean): Boolean {
        Settings.studyMode = on
        toast(
            if (on) "学霸模式已开启：答对后继续出下一题"
            else "学霸模式已关闭：恢复按间隔守护"
        )
        if (on) {
            // 打开后立刻进入连续答题：没有待答题就直接开一轮并弹窗
            if (Settings.enabled) {
                GuardService.start(this)
                GuardService.requestQuizNow(this)
                // 学霸模式一开就接管屏幕，设置页必须退出：
                // 否则答题窗一直压在设置页上面，家长用 PIN 退出学霸模式、答题窗一收
                // 就露出还没关的设置页，看起来像「没退出」而不是回到守护。
                finish()
            }
        }
        refreshStatus()
        return true
    }

    // ------------------------------------------------- 深度自愈 / 复活通道 / 防卸载

    /** 后台弹题豁免（悬浮窗权限）行：展示三源明细，点按重新探测并跳系统授权页（改造项 ⑦） */
    private fun onOverlayRowClick() {
        OverlayAccess.invalidate()
        val detail = OverlayAccess.describe(this)
        val ownerOk = KioskLock.isDeviceOwner(this)
        val overlayOk = OverlayAccess.canDraw(this)
        val balBlocked = GuardService.balBlockedAt > 0L &&
            System.currentTimeMillis() - GuardService.balBlockedAt < 24 * 60 * 60 * 1000L
        val msg = buildString {
            append("三源探测：$detail\n\n")
            when {
                overlayOk -> append("当前已取得后台启动豁免，孩子按 HOME 会被立刻拉回答题页。\n\n")
                ownerOk -> append("本机已是设备所有者，答题中 HOME 由系统层吞掉，本项非必需（仅视频 App 前台时有用）。\n\n")
                else -> {
                    append("重要：本机未激活设备所有者，这一项是必需的。\n")
                    append("没有它，系统会静默拦掉「按 HOME 后拉回答题页」的后台启动请求（BAL_BLOCK）：")
                    append("App 不报错、不崩溃，孩子按一下 HOME 就停在桌面，守护等于失效。\n\n")
                    if (balBlocked) append("诊断：已实际检测到答题页拉起被系统拦掉，请立即开启本项。\n\n")
                }
            }
            append("说明：本应用不用悬浮窗弹题，本权限仅用于取得「后台启动 Activity」的系统豁免。\n\n")
            append("系统开关显示「开」但实际受限时，可用电脑执行：\n")
            append("adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow")
        }
        AlertDialog.Builder(this)
            .setTitle("后台弹题豁免（悬浮窗权限）")
            .setMessage(msg)
            .setPositiveButton("去系统设置授权") { _, _ ->
                try {
                    SettingsGuard.grantEntry("悬浮窗豁免")
                    startActivity(
                        Intent(
                            SysSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (t: Throwable) {
                    toast("本机没有悬浮窗授权页，请用 adb 命令授权")
                }
            }
            .setNeutralButton("复制 adb 命令") { _, _ ->
                copyText(
                    "电视小卫士_悬浮窗豁免命令",
                    "adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow"
                )
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 深度自愈是否可用：只看是否持有 WRITE_SECURE_SETTINGS（改造项 ② 的前提） */
    private fun deepHealGranted(): Boolean = PermissionHealer.hasWriteSecureSettings(this)

    private fun deepHealStatusText(): String =
        if (deepHealGranted()) "已开启（无障碍被清掉时自动补回）"
        else "未开启（可选，开启后自愈更强）"

    /** 深度自愈由 adb 一次性授权，这里给出命令与说明，不引导家长乱点系统开关 */
    private fun showDeepHealDialog() {
        val cmd = "adb shell pm grant $packageName ${PermissionHealer.PERM_WRITE_SECURE_SETTINGS}"
        val msg = buildString {
            if (deepHealGranted()) {
                append("深度自愈已开启。\n\n")
                append("本应用已持有 WRITE_SECURE_SETTINGS，可在无障碍开关被系统清理后自行补回：\n")
                append("· 只把本应用自身追加到无障碍列表，不改动其他服务；\n")
                append("· 发现「串在但未连接」时先摘除、1.5 秒后再补回（10 分钟最多一次）。\n\n")
                append("如需取消授权，执行：\n")
                append("adb shell pm revoke $packageName ${PermissionHealer.PERM_WRITE_SECURE_SETTINGS}")
            } else {
                append("这是可选增强项，不开启也不影响日常守护。\n\n")
                append("开启后本应用能自己把「无障碍守护通道」补回系统列表，")
                append("解决部分电视清理无障碍开关后、重启也拉不起守护的问题。\n\n")
                append("开启方式（电视需已开 ADB 调试，电脑执行一次即可）：\n")
                append(cmd)
            }
        }
        AlertDialog.Builder(this)
            .setTitle("深度自愈（可选）")
            .setMessage(msg)
            .setPositiveButton("复制命令") { _, _ ->
                copyText("电视小卫士_深度自愈授权命令", cmd)
            }
            .setNeutralButton("立即自愈一次") { _, _ ->
                // 未授权时 PermissionHealer 内部会静默跳过，不会写坏系统
                val changed = PermissionHealer.heal(this, "设置页手动触发")
                toast(
                    if (changed) "已补回无障碍通道，请查看状态行"
                    else if (!deepHealGranted()) "尚未授权深度自愈，已跳过"
                    else "当前无需修复"
                )
                refreshStatus()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun notifyListenerEnabled(): Boolean = try {
        val flat = SysSettings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        flat.contains(packageName)
    } catch (t: Throwable) {
        false
    }

    /** 通知监听复活通道：跳系统页 + 给 adb 命令（改造项 ⑥） */
    private fun openNotificationListenerSettings() {
        val comp = GuardRevivalListener.componentName(this)
        val adbCmd = "adb shell cmd notification allow_listener $comp"
        // 先让程序自己试一次：已持 WRITE_SECURE_SETTINGS 时可直接写回系统列表，家长一次都不用点
        if (PermissionHealer.ensureNotificationListener(this, "设置页手动触发")) {
            refreshStatus()
            toast("已由程序自动开通通知监听，无需手动操作")
            return
        }
        try {
            SettingsGuard.grantEntry("通知使用权")
            startActivity(Intent(SysSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            toast("请找到「电视小卫士」并打开开关（不读取通知内容）")
        } catch (t: Throwable) {
            // 部分电视裁掉了这个页面
            AlertDialog.Builder(this)
                .setTitle("通知监听复活（可选）")
                .setMessage(
                    "本机没有独立的通知使用权页面。\n\n可用 adb 授权（电脑执行一次）：\n$adbCmd" +
                        "\n\n授权后系统会长期保持连接，进程被清理后靠它把守护拉回来。" +
                        "本服务只做拉起，不读取、不记录任何通知内容。"
                )
                .setPositiveButton("复制命令") { _, _ ->
                    copyText("电视小卫士_通知监听授权命令", adbCmd)
                }
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    /** 设备管理员是否已激活（改造项 ⑩） */
    private fun deviceAdminActive(): Boolean = try {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        dpm.isAdminActive(ComponentName(this, GuardDeviceAdmin::class.java))
    } catch (t: Throwable) {
        false
    }

    private fun adminStatusText(): String =
        if (deviceAdminActive()) "已激活（卸载需先取消）" else "未激活（可选）"

    /** 「设备所有者（锁 HOME）」行的值文案 */
    /**
     * 设备所有者弹窗：展示状态 + 可直接复制的 adb 命令 + 前置条件说明。
     * 这里只做「展示与复制」，真正的授权必须由家长在电脑上执行，App 无权自封 owner。
     */
    private fun showDeviceOwnerDialog() {
        val cmd = KioskLock.adbCommand(this)
        val owner = KioskLock.isDeviceOwner(this)
        val body = if (owner) {
            "当前状态：已激活。\n\n" +
                "答题会话内由系统层禁用 HOME（Lock Task），按 HOME 无任何反应；" +
                "答对收窗、家长进设置页后自动恢复。\n\n" +
                "如需取消，可在电脑执行：\n" +
                "adb shell dpm remove-active-admin $packageName/${GuardDeviceAdmin::class.java.name}\n" +
                "（部分机型需先恢复出厂，否则无法解除设备所有者）"
        } else {
            "当前状态：未激活。\n\n" +
                "第一步（摘掉本应用登记的同步账户，dpm 要求设备无账户）：\n" +
                KioskLock.prepareCommand(this) + "\n\n" +
                "第二步（授权，只需一次）：\n$cmd\n\n" +
                "前置条件：\n" +
                "1. 需先移除电视上的所有账户，如失败需恢复出厂；本应用自己的 guard 账户由第一步自动摘除；\n" +
                "2. 若仍失败，只能恢复出厂设置后重装本应用再执行；\n" +
                "3. 未激活时不影响使用，答题中仍走原有的后台拉回方案。"
        }
        AlertDialog.Builder(this)
            .setTitle("设备所有者（从根本上禁用 HOME）")
            .setMessage(body)
            .setPositiveButton("复制授权命令") { _, _ ->
                copyText("电视小卫士_设备所有者命令", cmd)
            }
            .setNeutralButton("复制第一步命令") { _, _ ->
                copyText("电视小卫士_设备所有者准备命令", KioskLock.prepareCommand(this))
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun toggleDeviceAdmin() {
        if (deviceAdminActive()) {
            AlertDialog.Builder(this)
                .setTitle("取消防卸载保护？")
                .setMessage(
                    "取消后，孩子可以在系统里直接卸载「电视小卫士」，管控立即失效。\n\n" +
                        "如果只是想暂时停用，请关闭「守护开关」，不必取消此项。\n" +
                        "确认取消请到：设置 → 安全 → 设备管理器 → 电视小卫士 → 取消激活。"
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        try {
            // 这一跳会进系统 DeviceAdminAdd 授权页，不放行就会被自己的设置拦截拉回设置界面
            SettingsGuard.grantEntry("设备管理员")
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(
                    DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                    ComponentName(this@SettingsActivity, GuardDeviceAdmin::class.java)
                )
                putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "激活后卸载本应用需要先取消激活，可防止孩子随手卸载。本应用不申请锁屏、清数据等任何高危能力。"
                )
            }
            startActivity(intent)
        } catch (t: Throwable) {
            toast("本机没有设备管理员入口，可跳过此项")
        }
    }

    /**
     * 三档标注：状态文案后面统一带上「自动完成 / 需一次点击 / 需 adb」。
     */
    private fun withTier(status: String, tier: String): String = "$status · $tier"

    // ------------------------------------------------------------ 电池优化 / 通知权限

    /**
     * 电池优化白名单（Doze 豁免）是否已生效。
     *
     * 走官方 PowerManager.isIgnoringBatteryOptimizations —— 它读的就是系统的
     * deviceidle 白名单，和 adb 的 `dumpsys deviceidle whitelist +包名` 是同一份数据，
     * 所以「Intent 一跳」与「adb 命令」两条路径的结果在这里能统一判断。
     */
    private fun batteryWhitelisted(): Boolean = try {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(packageName)
    } catch (t: Throwable) {
        false
    }

    /**
     * 电池优化白名单：应用内直接发起系统授权对话框。
     *
     * ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 是官方唯一能在应用内申请的入口，
     * 弹的是系统自带的「是否允许后台运行」对话框，家长点一次「允许」即可，
     * 不用自己去「设置 → 电池 → 电池优化」里翻找本应用。
     */
    private fun requestBatteryWhitelist() {
        if (batteryWhitelisted()) {
            toast("已在白名单中，后台不会被休眠")
            return
        }
        try {
            val intent = Intent(SysSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivityForResult(intent, REQ_BATTERY)
        } catch (t: Throwable) {
            // 个别 ROM 把这个 action 屏蔽了，退回「电池优化列表」总入口，家长手动勾一次
            try {
                startActivityForResult(
                    Intent(SysSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                    REQ_BATTERY
                )
                toast("请在列表里把「电视小卫士」设为不优化")
            } catch (t2: Throwable) {
                toast("本机没有电池优化入口，可执行一键命令里的 dumpsys deviceidle whitelist")
            }
        }
    }

    /** Android 13+ 通知运行时权限是否已授予（低版本系统默认视为已允许） */
    private fun postNotificationsGranted(): Boolean =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) true
        else checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    /** 点按「通知权限」行：立即补发一次运行时权限请求（进页时已自动请求过） */
    private fun requestPostNotificationNow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            toast("当前系统版本无需单独授权通知")
            return
        }
        if (postNotificationsGranted()) {
            toast("通知权限已允许")
            return
        }
        // 家长若选过「拒绝且不再询问」，系统不会再弹框，只能引导去应用通知页手动开
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
    }

    /** 统一的剪贴板写入 */
    private fun copyText(label: String, text: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            toast("已复制到剪贴板")
        } catch (t: Throwable) {
            Log.w(TAG, "复制失败: ${t.message}")
            toast("复制失败，请检查系统是否限制了剪贴板访问")
        }
    }

    private fun changePin() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "4 位数字"
            // 改造项 ⑧：PIN 已改为 PBKDF2 单向存储，无法回显当前值，这里留空让家长输入新 PIN
            setText("")
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        val wrapper = LinearLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(8))
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("设置新的家长 PIN")
            .setView(wrapper)
            .setPositiveButton("保存") { _, _ ->
                val p = input.text?.toString()?.trim() ?: ""
                if (p.length == 4 && p.all { it.isDigit() }) {
                    // PBKDF2 派生几百毫秒，放后台线程，避免主线程掉帧
                    val ctx = applicationContext
                    Thread({
                        PinStore.setPin(ctx, p)
                        runOnUiThread { toast("PIN 已更新（已加密存储）") }
                    }, "pin-set").apply { isDaemon = true }.start()
                } else {
                    toast("必须是 4 位数字")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun resetStats() {
        AlertDialog.Builder(this)
            .setTitle("确定重置所有统计与答题记录？")
            .setPositiveButton("重置") { _, _ ->
                val sp = getSharedPreferences("tvquiz_settings", MODE_PRIVATE)
                val editor = sp.edit()
                sp.all.keys.filter { it.startsWith("stat_") }.forEach { editor.remove(it) }
                editor.apply()
                Settings.clearAnswerLog()
                toast("统计与记录已清空")
                refreshStatus()
                refreshRecords()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------------ 工具

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun textViewBold(tv: TextView) {
        tv.typeface = android.graphics.Typeface.create(
            android.graphics.Typeface.DEFAULT,
            android.graphics.Typeface.BOLD
        )
    }

    private fun String.replacedByStar(): String = "*".repeat(length.coerceAtLeast(4))

    private fun minutes(ms: Long): String {
        val totalSec = ms / 1000
        val m = totalSec / 60
        val s = totalSec % 60
        return "${m}分${s}秒"
    }
}
