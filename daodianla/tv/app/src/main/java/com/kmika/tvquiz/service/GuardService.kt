package com.kmika.tvquiz.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.kmika.tvquiz.MainActivity
import com.kmika.tvquiz.QuizActivity
import com.kmika.tvquiz.R
import com.kmika.tvquiz.SettingsActivity
import com.kmika.tvquiz.core.ExternalUi
import com.kmika.tvquiz.core.KioskLock
import com.kmika.tvquiz.core.OverlayAccess
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings
import com.kmika.tvquiz.core.StateStore
import com.kmika.tvquiz.data.QuestionBank
import com.kmika.tvquiz.data.QuizEngine
import com.kmika.tvquiz.ui.OverlayController
import com.kmika.tvquiz.ui.QuizUi

/**
 * 守护服务：常驻前台服务，每秒 tick 一次。
 *
 * 职责：
 * - 累计「实际观看时长」；
 * - 到点唤起整屏答题页（1.0.18 起唯一的弹题通道，悬浮窗已下线）；
 * - 开机后延迟 5 秒恢复未完成的弹窗（原题重现）；
 * - 维护 pending 状态并定期落盘。
 */
class GuardService : Service() {

    companion object {
        private const val TAG = "GuardService"

        const val ACTION_START = "com.kmika.tvquiz.action.START"
        const val ACTION_STOP = "com.kmika.tvquiz.action.STOP"
        const val ACTION_FROM_BOOT = "com.kmika.tvquiz.action.FROM_BOOT"
        const val ACTION_TICK_NOW = "com.kmika.tvquiz.action.TICK_NOW"
        const val ACTION_OPEN_SETTINGS = "com.kmika.tvquiz.action.OPEN_SETTINGS"

        /** 立刻出一题（学霸模式刚打开时用：不等间隔、不等观看判定） */
        const val ACTION_QUIZ_NOW = "com.kmika.tvquiz.action.QUIZ_NOW"

        /** 1.0.10：服务被系统回收后，由闹钟把守护重新拉起来 */
        const val ACTION_AUTO_RESTART = "com.kmika.tvquiz.action.AUTO_RESTART"

        /** 服务销毁后延迟多久重启：5 秒，足够系统收尾又不留太长管控空窗 */
        private const val RESTART_DELAY_MS = 5000L

        /** 拉起失败后的补刀延迟 */
        private const val RESTART_RETRY_DELAY_MS = 2000L

        private const val REQ_AUTO_RESTART = 0x7201
        internal const val EXTRA_RESTART_RETRY = "restart_retry"

        // v2：IMPORTANCE_MIN 在电视 ROM 上常常被折叠甚至不显示，家长根本翻不到这条
        // 唯一不依赖弹窗节奏的入口。改成 DEFAULT + 静音 + 只提醒一次，保证它在通知栏可见。
        private const val CHANNEL_ID = "tvquiz_guard_v2"
        private const val NOTIFICATION_ID = 0x7101

        /** 悬浮窗权限缺失告警通知：与常驻通知分 ID，避免互相覆盖 */
        private const val NOTIFICATION_ID_OVERLAY_WARN = 0x7102

        /** 拉起答题页后多久校验是否真的生效（BAL 拦截只能事后观察） */
        private const val LAUNCH_VERIFY_DELAY_MS = 2500L

        /** 悬浮窗权限告警的限频窗口：10 分钟，避免每秒 tick 变成通知轰炸 */
        private const val OVERLAY_WARN_INTERVAL_MS = 10 * 60 * 1000L

        /**
         * 最近一次确认「答题页被后台启动限制拦截」的时刻（0 = 正常）。
         *
         * 仅供家长侧界面展示：非设备所有者 + 无悬浮窗权限时，按 HOME 拉回会被系统
         * 静默丢弃，App 自身毫无异常，必须把这个事实暴露到设置页，否则无从排查。
         */
        @Volatile
        var balBlockedAt: Long = 0L
            private set

        private const val TICK_MS = 1000L

        /** 单次 tick 最多计入的观看时长：待机/卡顿后回来不允许一次补记一大段 */
        private const val MAX_TICK_DELTA_MS = TICK_MS * 3

        /**
         * 落盘频率。原来 15 tick（≈15 秒）写一次，服务被电视 ROM 回收时最多丢 15 秒累计；
         * 电视上进程被杀很常见，改成 5 tick（≈5 秒），把丢失窗口压到 5 秒以内。
         * 代价是每秒多一次 JSON 小文件写，实测开销可忽略。
         */
        private const val SAVE_EVERY_TICKS = 5

        private const val BOOT_RESUME_DELAY = 5000L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, GuardService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        /**
         * 开机广播里调用。
         *
         * @return 是否成功把启动请求交给了系统。失败（ROM 拦后台启动、进程额度用尽等）
         *         会返回 false，设置页「开机自启」那一行据此区分「广播收到了但服务没起来」。
         */
        fun startFromBoot(ctx: Context): Boolean {
            val i = Intent(ctx, GuardService::class.java).setAction(ACTION_FROM_BOOT)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
                true
            } catch (t: Throwable) {
                // Android 12+ 后台启动限制 / 国产 ROM 拦截：不抛给广播，记账后靠兜底通道
                Log.e(TAG, "开机启动服务被拒：${t.message}")
                RunLog.add("Guard", "开机启动服务被系统拒绝：${t.message}")
                false
            }
        }

        /** 让常驻守护立刻出一题（学霸模式开启时调用） */
        fun requestQuizNow(ctx: Context) {
            try {
                ctx.startService(Intent(ctx, GuardService::class.java).setAction(ACTION_QUIZ_NOW))
            } catch (t: Throwable) {
                Log.e(TAG, "立刻出题请求失败：${t.message}")
            }
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, GuardService::class.java).setAction(ACTION_STOP))
        }

        /**
         * 是否允许自动拉起守护。
         *
         * 两种情况必须放行「不拉起」：
         * 1. 家长在设置里主动停了守护（Settings.enabled = false）；
         * 2. 家长还没完成首次初始化（守护从没成功跑起来过），此时被回收是正常的进程生命周期。
         */
        fun shouldAutoRestart(): Boolean = Settings.enabled && Settings.guardInited

        /**
         * 1.0.10 自愈：用 AlarmManager 排一颗延迟闹钟，把被系统回收的守护拉回来。
         *
         * 只用于「服务销毁」这一路径，不替代 [GuardKeeper] 的周期心跳，两者互不冲突。
         * minSdk 22 环境统一用 set()：setExact 在 API 31+ 需要精确闹钟权限，
         * 5 秒延迟也完全不需要精确性，用 set() 更稳。
         */
        fun scheduleSelfRestart(ctx: Context, delayMs: Long = RESTART_DELAY_MS, retry: Boolean = false) {
            val app = ctx.applicationContext
            if (!shouldAutoRestart()) {
                RunLog.add(
                    "Guard",
                    "服务销毁但不自动拉起（守护开关=${Settings.enabled}，" +
                        "首次初始化=${Settings.guardInited}）"
                )
                return
            }
            val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            if (am == null) {
                RunLog.add("Guard", "闹钟自愈排不上：AlarmManager 不可用")
                return
            }
            val pi = restartPendingIntent(app, retry)
            try {
                // 非精确闹钟（API 19 起 set 即非精确），不需要 SCHEDULE_EXACT_ALARM
                am.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    android.os.SystemClock.elapsedRealtime() + delayMs,
                    pi
                )
                RunLog.add(
                    "Guard",
                    "${delayMs / 1000} 秒后由闹钟自愈拉起守护" + if (retry) "（重试）" else ""
                )
            } catch (t: Throwable) {
                Log.e(TAG, "闹钟自愈排期失败：${t.message}")
                RunLog.add("Guard", "闹钟自愈排期失败：${t.message}")
            }
        }

        /** 服务已经跑起来 / 家长主动停止时，撤掉还没响的自愈闹钟 */
        fun cancelSelfRestart(ctx: Context) {
            val app = ctx.applicationContext
            val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            try {
                am.cancel(restartPendingIntent(app, false))
                am.cancel(restartPendingIntent(app, true))
            } catch (t: Throwable) {
                Log.w(TAG, "撤销自愈闹钟失败：${t.message}")
            }
        }

        private fun restartPendingIntent(app: Context, retry: Boolean): PendingIntent {
            val i = Intent(app, GuardRestartReceiver::class.java)
                .setAction(ACTION_AUTO_RESTART)
                .putExtra(EXTRA_RESTART_RETRY, retry)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags = flags or PendingIntent.FLAG_IMMUTABLE
            }
            val requestCode = if (retry) REQ_AUTO_RESTART + 1 else REQ_AUTO_RESTART
            return PendingIntent.getBroadcast(app, requestCode, i, flags)
        }

        /** 通知栏 / 外部入口：先收掉答题窗，再打开家长设置页 */
        fun openSettings(ctx: Context) {
            ctx.startService(Intent(ctx, GuardService::class.java).setAction(ACTION_OPEN_SETTINGS))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var detector: WatchDetector
    private lateinit var overlay: OverlayController

    private var tickCount = 0

    /** 上一次 tick 的 elapsedRealtime 时刻，用来算真实间隔（0 表示尚未开始） */
    private var lastTickAtRealtime = 0L

    /** 设置页「拉起中」标记连续无实例的秒数，用于识别僵尸标记 */
    private var staleLaunchTicks = 0
    private var resumeTaskPosted = false
    private var lastLaunchAt = 0L

    /** 最近一次发起「拉起答题页」的 elapsedRealtime 时刻，用于事后校验是否真被拉起 */
    private var pendingLaunchAt = 0L

    /** 上一次发悬浮窗权限告警的 elapsedRealtime 时刻（限频用） */
    private var lastOverlayWarnAt = 0L

    /** 已答对、正在展示反馈：3 秒停留期内不再接受任何作答 */
    private var correctHold = false

    /** 上一次写进 [RunLog] 的状态摘要，避免每秒刷同一行 */
    private var lastRunStateKey = ""

    private fun logState(key: String, msg: String) {
        if (key == lastRunStateKey) return
        lastRunStateKey = key
        Log.d(TAG, msg)
        RunLog.add("Guard", msg)
    }

    /**
     * 屏幕与解锁广播。
     *
     * Android 8.0+ 起 SCREEN_ON / USER_PRESENT 不再投递到 manifest 接收器，
     * 只能靠服务里动态注册——这正是「待机唤醒后弹窗消失、计时不走」的修复点：
     * 电视待机时系统会冻结闹钟与网络，唤醒后必须立刻续期心跳并把服务自检一遍。
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    // 唤醒：续期心跳 + 自检（tick 停了就说明服务僵住，只能靠外部闹钟拉）
                    GuardKeeper.markTick(this@GuardService)
                    GuardKeeper.schedule(this@GuardService)
                    handler.post { checkAliveOnWake() }
                }

                Intent.ACTION_SCREEN_OFF -> {
                    // 待机前把心跳续上：待机期间系统不派发闹钟，先把时间点刷新掉，
                    // 唤醒后 isStale() 才不会因为「长时间没 tick」误判服务已死
                    GuardKeeper.markTick(this@GuardService)
                    GuardKeeper.schedule(this@GuardService)
                    StateStore.save(StateStore.load())
                }

                Intent.ACTION_USER_PRESENT -> handler.post { tryShowPendingIfNeeded() }
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            // 用真实时间差累计，而不是固定 +1000ms：
            // postDelayed 只保证「至少等 1000ms」，一旦主线程被占（老电视上查 UsageStats 就能
            // 占掉几百毫秒），实际周期会变成 1.2~2 秒。固定累加会让倒计时比墙钟慢，表现为
            // 「到点了却晚弹」。这里按 elapsedRealtime 的真实间隔累加，并在 doTick 里做上界钳制。
            val now = android.os.SystemClock.elapsedRealtime()
            val delta = if (lastTickAtRealtime > 0L) now - lastTickAtRealtime else TICK_MS
            lastTickAtRealtime = now
            try {
                doTick(delta)
            } catch (t: Throwable) {
                Log.e(TAG, "tick 异常", t)
            } finally {
                handler.postDelayed(this, TICK_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        detector = WatchDetector(this)
        overlay = OverlayController(applicationContext)

        RunLog.init(this)
        RunLog.add("Guard", "服务启动 pid=${android.os.Process.myPid()}")

        startAsForeground()
        registerScreenReceiver()

        // 前台取证挪到后台线程：tick 只读快照，主线程不再被 UsageStats 阻塞
        detector.startSampling()

        // 走到这里说明服务真的初始化完成：允许后续被系统回收时闹钟自愈拉起
        Settings.guardInited = true
        // 已经跑起来了，撤掉销毁时排的自愈闹钟，避免重复拉起
        cancelSelfRestart(this)

        // 系统闹钟心跳：服务被电视 ROM 回收后靠它拉回来
        GuardKeeper.schedule(this)
        GuardKeeper.markTick(this)

        // 无论怎么起来的，先把未完成的那一轮盯住
        val state = StateStore.load()
        // 改造项 ⑩：进程被杀期间漏掉的观看时长，在这里补算（只补 5s~10min，见类注释）
        BlackoutCompensator.apply(this)
        if (state.pending) {
            Log.i(TAG, "发现未完成的弹窗，sessionId=${state.sessionId}")
        }
        state.lastBootCount = com.kmika.tvquiz.core.BootInfo.count()
        StateStore.save(state)

        // 改造项 ③：服务启动也是一次自愈时机（例如被同步框架 / 看门狗拉起后）
        GuardRepair.ensureAndHeal(this, "服务启动")

        handler.post(ticker)
        scheduleBootSelfChecks()
    }

    /**
     * 开机后 10s / 30s / 60s 三次服务存活自检（服务侧）。
     *
     * 服务内的自检只能证明「本进程还活着」，真被 ROM 杀掉时它不会执行，
     * 那种情况由 [GuardKeeper.scheduleBootChecks] 的闹钟 + [BootCheckReceiver] 兜住；
     * 这里补的是另一类故障：进程活着但 tick 循环僵住（电视休眠后常见），
     * 自检发现 tick 长时间没动就重启 ticker 并续期心跳。
     */
    private fun scheduleBootSelfChecks() {
        val delays = longArrayOf(10_000L, 30_000L, 60_000L)
        delays.forEachIndexed { i, delay ->
            handler.postDelayed({
                val now = System.currentTimeMillis()
                val lastTick = GuardKeeper.persistedTickAt(this)
                val tickGap = if (lastTick <= 0L) -1L else now - lastTick
                // 服务刚起来 10 秒，tick 一定在动；gap 异常大说明 ticker 被卡住过
                RunLog.add(
                    "Boot",
                    "开机自检#${i + 1}（${delay / 1000}s）：服务存活 pid=${android.os.Process.myPid()}，tick 间隔=${tickGap}ms"
                )
                if (tickGap < 0L || tickGap > 8000L) {
                    RunLog.add("Boot", "开机自检#${i + 1}：tick 已僵住，重启主循环")
                    handler.removeCallbacks(ticker)
                    handler.post(ticker)
                }
                GuardKeeper.markTick(this)
                GuardKeeper.schedule(this)
                GuardJobService.schedule(this)
            }, delay)
        }
    }

    /** 待机唤醒后的自检：tick 僵住就重启主循环，避免唤醒后计时不走 */
    private fun checkAliveOnWake() {
        val lastTick = GuardKeeper.persistedTickAt(this)
        val gap = if (lastTick <= 0L) -1L else System.currentTimeMillis() - lastTick
        RunLog.add("Guard", "屏幕唤醒自检：tick 间隔=${gap}ms，pending=${StateStore.load().pending}")
        if (gap < 0L || gap > 30_000L) {
            RunLog.add("Guard", "唤醒后 tick 僵住，重启主循环")
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        }
        tryShowPendingIfNeeded()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Settings.enabled = false
                // 家长主动停：撤掉所有自愈通道，别把它又拉起来
                cancelSelfRestart(this)
                dismissOverlay()
                // 停守护的这一刻就把未完成的题作废并收窗，否则 pending 会留在
                // 磁盘里，孩子下次点开应用还会被锁在答题页上
                QuizEngine.clearPendingForDisabled()
                QuizActivity.closeIfAlive()
                MainActivity.closeIfAlive()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_FROM_BOOT -> {
                if (!resumeTaskPosted) {
                    resumeTaskPosted = true
                    // 开机后系统还在忙，延迟 5 秒再恢复，避免窗口被系统抢掉
                    handler.postDelayed({ tryShowPendingIfNeeded() }, BOOT_RESUME_DELAY)
                }
            }

            ACTION_TICK_NOW -> handler.post {
                // 手动测试不受 enabled 开关限制，只要能抽到题就弹
                if (QuizEngine.triggerSession()) showCurrentQuestion()
            }

            ACTION_QUIZ_NOW -> handler.post {
                // 学霸模式：家长刚打开开关就立刻开工，没有待答题就直接抽一轮
                if (!QuestionBank.isReady()) {
                    Log.i(TAG, "题库未就绪，立刻出题请求稍后由 tick 补上")
                    return@post
                }
                if (QuizEngine.isPending() || QuizEngine.triggerSession()) showCurrentQuestion()
            }

            ACTION_OPEN_SETTINGS -> handler.post { openParentSettings() }

            else -> handler.post { tryShowPendingIfNeeded() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 用户从最近任务里清掉 App：电视 ROM 常会顺手杀掉服务，这里立刻留一颗心跳自救 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        RunLog.add("Guard", "任务被移除，安排心跳自救")
        GuardKeeper.schedule(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        RunLog.add("Guard", "服务销毁（可能被系统回收）")
        handler.removeCallbacksAndMessages(null)
        // 停掉后台取证线程，避免重建服务时留下旧采样线程
        detector.stopSampling()
        lastTickAtRealtime = 0L
        try {
            unregisterReceiver(screenReceiver)
        } catch (t: Throwable) {
            Log.w(TAG, "注销广播失败: ${t.message}")
        }
        dismissOverlay()
        StateStore.save(StateStore.load())
        // 服务没了也要留一颗心跳，确保后面还能被拉回来
        GuardKeeper.schedule(this)
        // 1.0.10 补刀：心跳要等好几分钟，先排一颗 5 秒后的闹钟立刻拉回来。
        // 家长主动停止（enabled=false）或还没完成首次初始化时，内部会自行跳过。
        scheduleSelfRestart(this)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 主循环

    /** 上次「把答题窗重新置顶」的时刻，用于限频，避免每秒重贴窗口闪屏 */
    private var lastFrontRaiseMs = 0L
    private val FRONT_RAISE_GAP_MS = 3000L

    private fun doTick(rawDeltaMs: Long) {
        // tick 的真实间隔：正常 1 秒左右；主线程被卡过就是 2~3 秒；待机唤醒后可能是几十分钟。
        // 超过上界就按上界算，既补偿了卡顿导致的漏计，又不会待机一夜回来凭空加上一大段。
        val tickDeltaMs = rawDeltaMs.coerceIn(0L, MAX_TICK_DELTA_MS)

        // 心跳：告诉外部「守护还活着」，被 ROM 回收后由 GuardKeeper 判断是否要拉回
        GuardKeeper.markTick(this)

        val state = StateStore.load()

        // 家长主动跳去系统设置 / 安装器 / 浏览器：豁免期内既不弹题也不拉回，
        // 否则答题页会把安装器、系统设置整屏盖掉，家长的操作全部作废。
        if (ExternalUi.isHeld()) {
            logState("external-ui", "家长正在外部界面操作，暂不弹题")
            return
        }

        // 家长设置页在前台：不许再弹题盖住设置界面，也不累计观看时长
        if (SettingsActivity.isOpen) {
            // 「正在拉起」标记在没有真实实例时可能变成僵尸（拉起被系统拒绝/实例被秒杀），
            // 那样守护会被永久冻住，表现就是设置页早就关了却再也不弹题。
            // 连续 5 秒没有任何实例就把标记撤销，恢复计时。
            if (!SettingsActivity.isLive) {
                staleLaunchTicks++
                if (staleLaunchTicks >= 5) {
                    SettingsActivity.clearLaunching()
                    staleLaunchTicks = 0
                    Log.w(TAG, "设置页拉起标记超时，已撤销并恢复计时")
                }
            } else {
                staleLaunchTicks = 0
            }
            return
        }
        staleLaunchTicks = 0

        if (!Settings.enabled) {
            // 未启用守护：把窗口收干净，并且作废遗留 pending。
            // 否则家长关掉守护后，孩子（或家长自己）从桌面点开应用仍会被 LockTask 锁住答题。
            dismissOverlay()
            // 答题页可能仍在 LockTask 里（家长在设置页关掉守护，答题页被压在后面）：
            // 不收掉它，孩子按 HOME 依然被 LockTask 挡着，等于没关。
            com.kmika.tvquiz.QuizActivity.closeIfAlive()
            com.kmika.tvquiz.MainActivity.closeIfAlive()
            if (state.pending) {
                QuizEngine.clearPendingForDisabled()
                logState("disabled", "守护开关关闭，已作废遗留 pending")
            } else {
                logState("disabled", "守护开关关闭，不累计")
            }
            return
        }

        // 改造项 ⑨：管控期间孩子进系统设置（关无障碍 / 清数据 / 卸载）就弹整屏题。
        // 判定放这里而不是放在无障碍事件里：tick 是唯一「一定在跑」的主循环，
        // 无障碍通道可能没开；而且这里能顺带用 WatchDetector 的前台缓存，零额外开销。
        if (!state.pending) {
            // 必须用「原始」前台包名：detector.foregroundPackage() 走的是噪声过滤，
            // 系统设置包（com.android.settings 等）被当成噪声丢掉，用它永远判不出
            // 「孩子进了系统设置」，拦截等于失效；原始值还能带出 Activity 类名，
            // 供设备管理员授权页白名单做双保险。
            val fg = detector.rawForegroundPackage() ?: detector.foregroundPackage()
            if (SettingsGuard.shouldBlock(this, fg, detector.rawForegroundClass())) {
                SettingsGuard.markBlocked()
                RunLog.add("拦截", "前台=$fg 属于系统设置，弹出整屏答题")
                if (QuizEngine.triggerSession()) showCurrentQuestion()
                tickCount++
                if (tickCount % SAVE_EVERY_TICKS == 0) StateStore.save(state)
                return
            }
        }

        // 有待答题：保证窗口一直在
        if (state.pending) {
            // 答题期间孩子按 HOME 逃到桌面：把答题窗重新顶回前台。
            // 主力是答题页自己的 onUserLeaveHint 立即回拉，这里每秒兜一次底，
            // 覆盖「Activity 回拉被 ROM 静默拦掉」的情况。
            // 只在「答题窗还活着但已被压到后台」时才重新置顶，且至少间隔 3 秒。
            // 这里必须用 isShowing()（含 onPause 后 2.5 秒宽限）而不是 isVisible：
            // 系统弹层/通知栏/切前台瞬间都会让 onPause 把 isVisible 打成 false，
            // 若据此判定「窗口没了」，就会每 3 秒 startActivity 一次，屏幕反复闪。
            // 应用内做题页正在前台时不要置顶弹题窗：两页都活着时，
            // 「弹题窗置顶 → 做题页 onStop 回拉 → 弹题窗被盖 → 再次置顶」
            // 会形成两台 Activity 互相抢前台的死循环，电视上就是持续闪屏
            if (!MainActivity.isForeground &&
                !QuizActivity.isShowing() && (QuizActivity.isAlive || overlay.isShowing)
            ) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastFrontRaiseMs > FRONT_RAISE_GAP_MS) {
                    lastFrontRaiseMs = now
                    val overlayUp = if (overlay.isShowing) overlay.bringToFront() else false
                    if (!overlayUp && QuizActivity.isAlive) {
                        QuizActivity.bringToFront(this)
                    }
                }
            }
            // 注意：MainActivity（主界面/设置入口）不算「已有答题窗」。
            // 若把它算进去，答完收窗后回到主界面时会一直跳过补弹，pending 永久卡死，
            // 表现就是「答对一次后再也不弹题」。
            logState(
                "pending:${overlay.isShowing}:${QuizActivity.isAlive}",
                "pending 保活：overlay=${overlay.isShowing}, activity=${QuizActivity.isVisible}, " +
                    "alive=${QuizActivity.isAlive}, main=${MainActivity.isForeground}, " +
                    "session=${state.sessionId.take(8)}"
            )
            // 用过 isAlive：Activity 只是 onPause 时不要再 launch 一次，
            // 否则每次系统弹层都会新建/置顶一遍答题页，闪屏就是这么来的。
            if (!overlay.isShowing && !QuizActivity.isAlive) {
                tryShowPendingIfNeeded()
            }
            tickCount++
            if (tickCount % SAVE_EVERY_TICKS == 0) StateStore.save(state)
            return
        }

        // 生效间隔：家长设置的间隔（10 秒 / 5~30 分钟）
        val intervalMs = Settings.activeIntervalMs()

        // 停在答题页（悬浮窗 / 答题 Activity / 应用内做题页）期间，一律不累计观看时长：
        // 孩子把答题窗挂着不答、或反复进出做题页，都不能把倒计时耗到点再弹新题。
        // 注意：悬浮窗属于覆盖层，前台包名仍是底下的视频应用，靠前台判定拦不住，必须在这里短路。
        val answering = overlay.isShowing || QuizActivity.isVisible || MainActivity.isForeground
        if (answering) {
            tickCount++
            logState(
                "answering:${overlay.isShowing}:${QuizActivity.isVisible}:${MainActivity.isForeground}",
                "停留在答题页，不累计：overlay=${overlay.isShowing}, " +
                    "activity=${QuizActivity.isVisible}, main=${MainActivity.isForeground}, " +
                    "累计=${state.watchAccumMs}/${intervalMs}ms"
            )
            if (tickCount % SAVE_EVERY_TICKS == 0) StateStore.save(state)
            return
        }

        val watching = detector.isWatching()

        // 改造项 ⑩：给「进程被杀补算」留锚点（两个单调时钟 + 当时是否在看）
        BlackoutCompensator.markTick(this, watching)

        // 学霸模式：不看间隔，只要孩子在看电视就一直连续出题。
        // 答对后由 handleSelect 直接换下一题（窗口不关），这里只负责「窗口没了/还没起来」时补弹。
        if (Settings.studyMode) {
            tickCount++
            if (watching) {
                state.watchAccumMs = 0L
                triggerQuiz()
            } else {
                logState("study-idle:${detector.lastDecision}", "学霸模式：当前未在观看，暂停出题")
            }
            if (tickCount % SAVE_EVERY_TICKS == 0) StateStore.save(state)
            return
        }

        if (watching) {
            state.watchAccumMs += tickDeltaMs
            tickCount++

            if (state.watchAccumMs >= intervalMs) {
                Log.i(TAG, "到点弹题：累计=${state.watchAccumMs}ms ≥ 间隔=${intervalMs}ms")
                RunLog.add(
                    "Guard",
                    "到点弹题：累计=${state.watchAccumMs}ms ≥ 间隔=${intervalMs}ms"
                )
                triggerQuiz()
            } else {
                logState(
                    "on:${detector.lastDecision}",
                    "计时中：累计=${state.watchAccumMs}/${intervalMs}ms，判定=${detector.statusLabel()}"
                )
                if (tickCount % SAVE_EVERY_TICKS == 0) StateStore.save(state)
            }
        } else {
            tickCount++
            logState(
                "idle:${detector.lastDecision}",
                "未计时：累计=${state.watchAccumMs}/${intervalMs}ms，判定=${detector.statusLabel()}"
            )
            if (tickCount % SAVE_EVERY_TICKS == 0) {
                // 不计时的原因必须落日志：真机上「到点不弹」基本都是这里判成了不在看
                StateStore.save(state)
            }
        }
    }

    private fun triggerQuiz() {
        // 题库改成后台加载后，开机头一两秒可能还没就绪。这时必须「跳过」而不是
        // 当成「题库为空」去把 watchAccumMs 清零，否则开机后计时会被莫名重置。
        if (!QuestionBank.isReady()) {
            logState("bank-loading", "题库仍在后台加载（${QuestionBank.loadCostMs()}ms/上次），本轮暂不弹窗")
            return
        }
        val ok = QuizEngine.triggerSession()
        if (!ok) {
            // 题库空/落盘失败：清零重来，绝不因为异常把用户永久锁死
            val state = StateStore.load()
            state.watchAccumMs = 0L
            StateStore.save(state)
            return
        }
        showCurrentQuestion()
    }

    /**
     * 已存在答题窗时，这里只做「保活」，绝不再发起一次新的弹窗。
     *
     * 一个时刻屏幕上只允许有一个答题窗：
     * 悬浮窗在，就不拉 Activity；Activity 在，就不再贴悬浮窗。
     */
    private fun tryShowPendingIfNeeded() {
        val state = StateStore.load()
        if (!state.pending) return
        if (SettingsActivity.isOpen) {
            Log.d(TAG, "家长设置页在前台，暂不弹题")
            return
        }
        // 做题页自己做着题：屏幕已经被它占着，绝不贴悬浮窗、更不许把它收掉，
        // 否则「点开应用」会被守护自己顶成悬浮窗（或直接退回桌面）
        if (MainActivity.isForeground) {
            Log.d(TAG, "做题页在前台，交由它出题，跳过弹窗保活")
            return
        }
        // 用 isAlive 而不是 isVisible：Activity 只是短暂 onPause（系统弹层、切前台瞬间）
        // 时它仍然活着，再 launch 一次会把刚建好的答题页顶掉重建，视觉上就是闪一下。
        if (overlay.isShowing || QuizActivity.isAlive) {
            Log.d(
                TAG,
                "已有答题窗（overlay=${overlay.isShowing}, activity=${QuizActivity.isVisible}, " +
                    "alive=${QuizActivity.isAlive}），跳过重复弹窗"
            )
            return
        }
        showCurrentQuestion()
    }

    private fun showCurrentQuestion() {
        // 未就绪时 byId 必然返回 null，若不拦住会被误判成「状态里题目丢了」而重新抽题
        if (!QuestionBank.isReady()) {
            Log.i(TAG, "题库未就绪，暂不显示答题窗")
            return
        }
        var q = QuizEngine.currentQuestion()
        if (q == null) {
            Log.w(TAG, "pending 但题目丢失，重新抽题")
            if (!QuizEngine.triggerSession()) return
            q = QuizEngine.currentQuestion() ?: return
        }

        val order = QuizEngine.currentOrder()
        val wrong = QuizEngine.currentWrongCount()

        // 1.0.18：悬浮窗能力已移除。
        // 电视 ROM（小米 / 腾讯OS / 各类盒子）对 TYPE_APPLICATION_OVERLAY 的支持差异太大，
        // 有的不给权限、有的给了也抢不到遥控器焦点，行为不可预期。现在统一走整屏答题页，
        // 全机只有一条弹题通道，家长和孩子看到的表现一致。
        launchActivity()
    }

    private fun handleSelect(displayIndex: Int) {
        if (correctHold) return
        // 题库未就绪时 answer() 会返回 Broken 而清空本轮，这里直接忽略这次点击
        if (!QuestionBank.isReady()) return
        when (val result = QuizEngine.answer(displayIndex)) {
            is QuizEngine.Result.Correct -> {
                if (Settings.studyMode) {
                    // 学霸模式：答对不关窗，闪一下反馈就换下一题，窗口一直留着
                    correctHold = true
                    overlay.flash("答对啦！下一题…", 900L)
                    handler.postDelayed({
                        correctHold = false
                        if (!Settings.studyMode) return@postDelayed
                        if (QuizEngine.nextInStudyMode()) {
                            if (overlay.isShowing) {
                                showCurrentQuestion()
                            } else {
                                QuizActivity.refreshIfVisible()
                            }
                        } else if (overlay.isShowing) {
                            overlay.flash("题库暂时用完了，请家长更新题库", 4_000L)
                        }
                    }, 900L)
                    return
                }
                // 答对后不立刻收窗：先把「答对啦」留在屏幕上 3 秒，让孩子看清再退出
                correctHold = true
                overlay.flash("答对啦！", QuizUi.CORRECT_HOLD_MS + 300L)
                handler.postDelayed({
                    correctHold = false
                    dismissOverlay()
                    QuizActivity.finishIfVisible()
                    // 答对必须收窗：连做题页壳一起关，回到电视由守护服务下次再弹
                    MainActivity.closeIfAlive()
                    // 收窗后自家包会成为 UsageEvents 里最新的一条前台记录，
                    // 不清缓存会把「自己在前面」当成长期结论，导致后续永不累计。
                    detector.invalidateForeground()
                }, QuizUi.CORRECT_HOLD_MS)
            }

            is QuizEngine.Result.Wrong -> {
                val order = QuizEngine.currentOrder()
                if (overlay.isShowing) {
                    overlay.revealWrong(
                        question = result.question,
                        order = order,
                        chosenDisplayIndex = result.chosenDisplayIndex,
                        correctDisplayIndex = result.correctDisplayIndex,
                        onDone = ::advanceAfterWrong
                    )
                } else {
                    QuizActivity.revealWrongIfVisible(result)
                }
            }

            is QuizEngine.Result.Next -> {
                if (overlay.isShowing) {
                    overlay.render(result.question, result.order, result.wrongCount, true)
                } else {
                    QuizActivity.refreshIfVisible()
                }
            }

            is QuizEngine.Result.Exhausted -> {
                overlay.flash("题库暂时用完了，请家长检查题库")
                QuizActivity.notifyExhausted()
            }

            is QuizEngine.Result.Broken -> {
                // 状态坏了：直接清掉，避免把孩子锁死
                QuizEngine.unlockByParent()
                dismissOverlay()
                QuizActivity.finishIfVisible()
                MainActivity.closeIfAlive()
                detector.invalidateForeground()
            }
        }
    }

    /**
     * 家长在答题窗点「退出学霸模式」并验过 PIN：关掉学霸模式，恢复常规守护。
     *
     * 顺序很重要：先关开关再收窗，否则收窗瞬间的 tick 会判定为学霸模式又立刻弹一道新题。
     */
    private fun handleExitStudy() {
        Settings.studyMode = false
        RunLog.add("Guard", "家长退出学霸模式，恢复常规守护")
        correctHold = false
        QuizEngine.unlockByParent()
        dismissOverlay()
        QuizActivity.finishIfVisible()
        MainActivity.closeIfAlive()
        detector.invalidateForeground()
        // 常规守护从零开始累计，避免把学霸模式期间的时长接着算
        val st = StateStore.load()
        st.watchAccumMs = 0L
        StateStore.save(st)
    }

    /** 答错讲解看完后换下一题：原地刷新窗口，不重建 */
    private fun advanceAfterWrong() {
        val next = QuizEngine.moveToNext()
        if (next == null) {
            if (overlay.isShowing) overlay.flash("题库暂时用完了，请家长检查题库")
            else QuizActivity.notifyExhausted()
            return
        }
        if (overlay.isShowing) {
            overlay.render(next.question, next.order, next.wrongCount, flashWrong = false)
        } else {
            QuizActivity.refreshIfVisible()
        }
    }

    private fun handleParentUnlock() {
        QuizEngine.unlockByParent()
        dismissOverlay()
        QuizActivity.finishIfVisible()
        MainActivity.closeIfAlive()
        detector.invalidateForeground()
    }

    private fun launchActivity() {
        // 应用自己的做题页已在前台：绝不能用 QuizActivity 把它顶掉，
        // 否则冷启动时主页会被一闪而来的兜底页替换（家长进不去、孩子看不到题）
        if (MainActivity.isForeground) {
            Log.i(TAG, "做题页已在前台，跳过 Activity 兜底")
            return
        }

        // Activity 被 HOME 键切走后会被反复拉起，节流避免抖动
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastLaunchAt < 3000L) return
        lastLaunchAt = now

        // Activity 与悬浮窗互斥：拉起 Activity 前先收掉悬浮窗，避免两层答题界面叠在一起
        dismissOverlay()

        // Android 10+ 后台启动 Activity 受限：只有持有悬浮窗权限（或身为设备所有者）
        // 才被放行。缺权限时 startActivity 会被系统静默丢弃（BAL_BLOCK），既不抛异常
        // 也不出现在任务栈里，家长看到的就是「按 HOME 后一直停在桌面」，所以这里提前提示。
        val canBackgroundLaunch = KioskLock.isDeviceOwner(this) || OverlayAccess.canDraw(this)
        if (!canBackgroundLaunch) {
            Log.w(TAG, "缺少悬浮窗权限且非设备所有者：后台拉起答题页会被系统拦截（BAL）")
            warnOverlayMissing()
        }

        pendingLaunchAt = now
        try {
            QuizActivity.launch(this)
        } catch (t: Throwable) {
            Log.e(TAG, "启动答题 Activity 失败", t)
        }

        // 拉起结果必须校验：BAL 拦截是静默的，只能过几秒回头看它到底在不在
        handler.postDelayed({ verifyLaunch(now) }, LAUNCH_VERIFY_DELAY_MS)
    }

    /**
     * 校验上一次拉起是否真的生效，并把「被系统拦掉」的事实记进 [balBlockedAt]。
     *
     * 判定依据：拉起后 [LAUNCH_VERIFY_DELAY_MS] 内占屏的仍是答题界面，说明成功；
     * 两个界面都没起来且确无豁免权限，才能归因为后台启动限制，避免把正常时序当成故障。
     */
    private fun verifyLaunch(launchedAt: Long) {
        // 期间又有新的拉起，交给新一轮校验
        if (launchedAt != pendingLaunchAt) return

        if (MainActivity.isForeground || QuizActivity.isAlive) {
            if (balBlockedAt != 0L) Log.i(TAG, "答题页已恢复拉起，清除 BAL 拦截标记")
            balBlockedAt = 0L
            return
        }

        if (KioskLock.isDeviceOwner(this) || OverlayAccess.canDraw(this)) {
            Log.w(TAG, "答题页未在前台，但豁免权限齐全，按机会问题处理（下轮重试）")
            return
        }

        balBlockedAt = System.currentTimeMillis()
        Log.w(TAG, "答题页未拉起：确认被后台启动限制拦截（BAL），需家长授予悬浮窗权限")
        warnOverlayMissing()
    }

    /**
     * 发一条「请授予悬浮窗权限」的告警通知。
     *
     * 只在非设备所有者 + 无悬浮窗权限时才有意义，家长不点进来就永远不知道守护失效了。
     * 用时间戳限频，避免每秒 tick 变成通知轰炸。
     */
    private fun warnOverlayMissing() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastOverlayWarnAt < OVERLAY_WARN_INTERVAL_MS) return
        lastOverlayWarnAt = now

        try {
            createChannel()
            val pi = PendingIntent.getService(
                this,
                1,
                Intent(this, GuardService::class.java).setAction(ACTION_OPEN_SETTINGS),
                PendingIntent.FLAG_UPDATE_CURRENT or pendingImmutable()
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val n = builder.apply {
                setContentTitle("守护未生效：请授予悬浮窗权限")
                setContentText("未授予时按 HOME 无法拉回答题页（系统限制），点这里去开启")
                setSmallIcon(R.drawable.ic_launcher)
                setContentIntent(pi)
                setAutoCancel(true)
                setOnlyAlertOnce(true)
            }.build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID_OVERLAY_WARN, n)
        } catch (t: Throwable) {
            Log.w(TAG, "发送悬浮窗权限告警通知失败: ${t.message}")
        }
    }

    private fun dismissOverlay() {
        // 无条件调用：即使 isShowing 已为 false，也可能残留 view，交给 Controller 内部判定
        overlay.dismiss()
    }

    /**
     * 家长入口：答题页右下角齿轮 / 通知栏点击都走这里。
     *
     * 顺序很关键：先收掉答题窗，再拉起设置页，否则全屏悬浮窗会盖住设置界面。
     * pending 保持不变，家长退出设置页后由 tick 重新弹回原题。
     */
    private fun openParentSettings() {
        Log.i(TAG, "进入家长设置")
        SettingsActivity.markLaunching()
        dismissOverlay()
        QuizActivity.finishIfVisible()
        try {
            startActivity(
                Intent(this, SettingsActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                }
            )
        } catch (t: Throwable) {
            SettingsActivity.clearLaunching()
            Log.e(TAG, "打开家长设置失败", t)
        }
        // 后台启动 Activity 会被系统静默拦截（不抛异常），标记必须靠 watchdog 复位，
        // 否则 isOpen 永久为 true，守护 tick 每次都 return，题就再也不弹了。
        handler.postDelayed({
            if (SettingsActivity.isOpen && !SettingsActivity.isLive) {
                SettingsActivity.clearLaunching()
                Log.w(TAG, "家长设置页未真正拉起，已复位 launching 标记，弹题恢复")
            }
        }, 1500L)
    }

    // ------------------------------------------------------------------ 前台通知

    private fun startAsForeground() {
        createChannel()
        val pi = PendingIntent.getService(
            this,
            0,
            Intent(this, GuardService::class.java).setAction(ACTION_OPEN_SETTINGS),
            PendingIntent.FLAG_UPDATE_CURRENT or pendingImmutable()
        )
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.apply {
            setContentTitle(getString(R.string.app_name))
            setContentText("守护中：点这里进家长设置（需 PIN）")
            setSmallIcon(R.drawable.ic_launcher)
            setContentIntent(pi)
            setOngoing(true)
            setOnlyAlertOnce(true)
            setShowWhen(false)
        }.build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // FOREGROUND_SERVICE_TYPE_SPECIAL_USE 需要 API 34；低版本走 29 起的两参数重载
            // 即可（manifest 里已声明 foregroundServiceType，老 ROM 会忽略该属性）。
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "电视小卫士守护",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "守护服务常驻通知（家长入口，请勿屏蔽）"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun pendingImmutable(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE
        } else {
            0
        }

    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenReceiver, filter)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "注册屏幕广播失败: ${t.message}")
        }
    }
}
