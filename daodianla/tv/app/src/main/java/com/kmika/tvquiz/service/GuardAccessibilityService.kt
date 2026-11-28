package com.kmika.tvquiz.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings

/**
 * 无障碍守护通道（1.0.9 新增，改造项 ⑤ 扩展）。
 *
 * 一、抗 ROM 自启拦截
 * 国产电视 ROM（腾讯OS / 小米 / 创维等）普遍带「自启动管理」，默认拦截第三方应用，
 * 表现就是断电重启后 BOOT_COMPLETED 根本不派发 —— 静态接收器、闹钟自检、
 * 甚至进程级自愈全都没机会执行（进程压根没被拉起过），JobScheduler 持久任务
 * 在部分 ROM 上也一起被拦，于是守护彻底失联。
 * 无障碍服务不受自启动管理约束：家长手动开启一次后，系统每次开机都会 bind 本服务。
 *
 * 二、长按菜单键 3 秒唤出家长验证页
 * 悬浮窗只有在拿到输入焦点时才能收到遥控器按键，真机上很容易出现
 * 「窗口在、焦点不在」的情况（系统抢焦点 / 其他浮层在上），长按完全没反应。
 * 无障碍的按键过滤（flagRequestFilterKeyEvents）在系统层先拿到按键，
 * 不依赖窗口焦点，作为长按入口的第二条通路。
 *
 * 三、看门狗（改造项 ⑤）
 * 本服务是系统长期持有的连接，只要它活着就说明进程活着。反过来，
 * 一旦收到窗口变化事件但 [GuardService] 没在跑，就说明守护被 ROM 回收了 ——
 * 这正是「进程还活着、守护却没了」这类故障唯一的可观测信号，据此立刻拉起重排心跳。
 *
 * 四、按键过滤动态开关（改造项 ⑤）
 * 旧实现把 `flagRequestFilterKeyEvents` 写在 xml 里常开，等于无论家长开不开管控，
 * 系统都要把每一次按键投递给本服务，白耗电也毫无意义。现在按守护总开关动态开关：
 * 开启管控时保留该 flag（长按菜单键入口有效），关闭时摘掉（完全不碰按键）。
 *
 * 隐私边界：canRetrieveWindowContent=false，不读屏幕内容；
 * 事件只取类型用于看门狗，不看任何文本；按键只做长按时长判定，不落盘、不上报。
 */
class GuardAccessibilityService : AccessibilityService() {

    /** 可与悬浮窗一致的入口键并集（部分遥控器把菜单标成 SETTINGS / INFO / HELP） */
    private val downAt = HashMap<Int, Long>()

    /** 上次看门狗触发的时刻，用于 ≥5s 去抖（窗口变化事件可能连发） */
    private var lastWatchdogAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        try {
            RunLog.add("自启", "无障碍通道已连接（系统绑定），开始拉起守护")
            // 连接成功即最佳自愈时机：此时进程一定活着，且已经拿到无障碍通道
            GuardRepair.ensureAndHeal(this, "无障碍连接", force = true)
            startGuard("无障碍通道")
            // serviceInfo 在 onServiceConnected 刚回调时可能还没完全就位，稍后再同步一次 flag
            mainHandler.postDelayed({ syncKeyFilterFlags() }, 800L)
            RunLog.add(
                "入口",
                "无障碍通道已就绪：即使答题窗没有焦点，长按菜单键 ${ENTRY_HOLD_MS / 1000} 秒也能唤出家长验证"
            )
        } catch (t: Throwable) {
            RunLog.add("自启", "无障碍通道拉起失败：${t.message}")
        }
    }

    /**
     * 按键过滤：只认入口键的长按，其余一律放行。
     *
     * 返回 true 表示消费该事件（长按触发后不再下发给前台应用），
     * 返回 false 表示照常分发 —— 三个条件同时满足才消费，避免影响孩子正常换台。
     */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        // 总开关关闭时不应该还消费按键：xml 里的 flag 已被摘掉，
        // 但系统缓存/ROM 差异可能仍有漏进来的事件，这里再兜一层
        if (!Settings.enabled) return false
        val code = event.keyCode
        // 真机排查：adb logcat -s TVQuizA11y 就能看到入口键是否被无障碍拿到
        Log.d(TAG, "onKeyEvent action=${event.action} code=$code repeat=${event.repeatCount}")
        if (code !in ENTRY_KEYS) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) downAt[code] = SystemClock.elapsedRealtime()
            }

            KeyEvent.ACTION_UP -> {
                val down = downAt.remove(code) ?: return false
                val held = SystemClock.elapsedRealtime() - down
                if (held >= ENTRY_HOLD_MS) {
                    RunLog.add("入口", "无障碍通道捕获入口键长按 ${held}ms（keyCode=$code），唤出家长验证")
                    startGuard("长按入口", openSettingsOnRecover = true)
                    return true
                }
            }
        }
        return false
    }

    /**
     * 看门狗 + 按键过滤动态同步。
     *
     * 只关心 `TYPE_WINDOW_STATE_CHANGED`（配置里也只订阅这一类），
     * 不读取事件里的任何文本 / 包名以外的内容。
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        // 顺带把「包名 + Activity 类名」喂给系统设置拦截：这是设备管理员授权页
        // 类名白名单的第二路来源（第一路是 UsageStats 的 MOVE_TO_FOREGROUND 事件），
        // 无障碍没开时也不会影响主判定。
        SettingsGuard.noteForegroundActivity(
            event.packageName?.toString(),
            event.className?.toString()
        )
        // 家长随时可能开关守护总开关，这里跟着把按键过滤 flag 同步过去（内部有变化才写）
        if (Settings.enabled != lastKeyFilterState) syncKeyFilterFlags()
        if (!Settings.enabled) return
        if (GuardService.isRunning) return
        val now = SystemClock.elapsedRealtime()
        if (lastWatchdogAt > 0L && now - lastWatchdogAt < WATCHDOG_DEBOUNCE_MS) return
        lastWatchdogAt = now
        RunLog.add("自启", "看门狗：收到窗口变化但守护未运行，重新拉起并重排心跳")
        startGuard("看门狗")
    }

    /**
     * 按守护总开关同步 `flagRequestFilterKeyEvents`。
     *
     * 用 [setServiceInfo] 运行时改，不用重装 APK / 重开无障碍；
     * 家长关掉守护后，系统不再向本服务投递按键，省电也少一份隐私顾虑。
     */
    private fun syncKeyFilterFlags() {
        val info: AccessibilityServiceInfo = try {
            serviceInfo ?: return
        } catch (t: Throwable) {
            return
        }
        val want = Settings.enabled
        val flag = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        val has = (info.flags and flag) != 0
        lastKeyFilterState = want
        if (has == want) return
        info.flags = if (want) info.flags or flag else info.flags and flag.inv()
        try {
            setServiceInfo(info)
            RunLog.add("入口", "无障碍按键过滤已${if (want) "开启" else "关闭"}（跟随守护总开关）")
        } catch (t: Throwable) {
            Log.w(TAG, "同步按键过滤 flag 失败: ${t.message}")
        }
    }

    /**
     * 守护没跑就先拉起来。
     *
     * @param openSettingsOnRecover 只有家长主动长按入口键时才置 true；
     *   系统重连、看门狗等自愈场景必须保持 false，否则会盖住答题页。
     */
    private fun startGuard(reason: String, openSettingsOnRecover: Boolean = false) {
        if (!Settings.enabled) {
            RunLog.add("自启", "$reason 触发，但守护总开关关闭，忽略")
            return
        }
        if (!GuardService.isRunning) {
            GuardService.start(this)
            RunLog.add("自启", "$reason 拉起守护服务：${if (GuardService.isRunning) "成功" else "失败"}")
            GuardKeeper.schedule(this)
            GuardJobService.schedule(this)
            // 服务刚起，tick 需要一点时间初始化；延迟再开设置页，避免落在 startService 之前
            mainHandler.postDelayed({
                if (openSettingsOnRecover) GuardService.openSettings(this)
            }, 600L)
            return
        }
        // 只有家长主动长按入口键才唤出家长验证页。
        // 无障碍通道被系统重连（LockTask 上锁/解锁、进程复活都会触发 onServiceConnected）
        // 和看门狗都只负责自愈，绝不能弹设置页 —— 否则锁态下每次上锁都会盖住答题页，
        // 按键全落进 PIN 面板，表现为「按 OK 无法答题」。
        if (openSettingsOnRecover) GuardService.openSettings(this)
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        isConnected = false
        RunLog.add("自启", "无障碍通道被系统解绑（家长可能关闭了无障碍权限）")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isConnected = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TVQuizA11y"

        /** 真机长按判定阈值，与浮窗/Activity 侧保持一致 */
        private const val ENTRY_HOLD_MS = 3000L

        /** 看门狗去抖：窗口变化事件很密，5 秒内只处理一次 */
        private const val WATCHDOG_DEBOUNCE_MS = 5000L

        private val ENTRY_KEYS = intArrayOf(
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_HELP
        )

        private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

        /**
         * 服务是否真的连上了。
         *
         * 供 [PermissionHealer] 区分「串在但没连上」和「串在且正常」：
         * 前者要摘掉重挂，后者不能动（摘掉会打断家长正在用的无障碍）。
         */
        @Volatile
        var isConnected: Boolean = false
            private set

        /** 上次同步到系统的按键过滤状态，避免每个窗口事件都去写 serviceInfo */
        @Volatile
        private var lastKeyFilterState: Boolean? = null
    }
}
