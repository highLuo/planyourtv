package com.kmika.tvquiz.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.kmika.tvquiz.core.BootInfo
import com.kmika.tvquiz.core.PinStore
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings
import com.kmika.tvquiz.core.StateStore

/**
 * 开机自启。电视断电重上电、待机唤醒、覆盖安装后走的都是这条路。
 *
 * ## 为什么改成 goAsync
 *
 * 旧实现在 onReceive 里同步做完「读状态 → 数开机次数 → 写统计 → 存盘」才 startService。
 * 开机时系统广播有硬性处理时限（前台广播 10 秒，超时直接 ANR 杀进程），
 * 老电视上读 7MB 题库缓存 + SharedPreferences 首读 + StateStore 双槽落盘很容易卡住，
 * 结果就是服务根本没机会启动，家长看到的现象正是「重启后守护不启动」。
 *
 * 现在：**先 startService（一次 binder 调用，几十微秒），再 goAsync 把记账丢到后台线程**，
 * 广播窗口内不做任何磁盘 I/O。
 *
 * ## 触发源
 *
 * 不同 ROM 派发的开机 action 不一样，这里把所有已知的都挂上（都用字面量，避免 lint InlinedApi）：
 * - BOOT_COMPLETED：标准开机
 * - LOCKED_BOOT_COMPLETED：直接启动（开机即在锁屏前派发，配合 directBootAware）
 * - QUICKBOOT_POWERON / com.htc.intent.action.QUICKBOOT_POWERON：HTC/部分国产 ROM 的「快速开机」
 * - MY_PACKAGE_REPLACED：覆盖安装后
 * - USER_PRESENT / SCREEN_ON：待机唤醒兜底（8.0+ 不会投递到 manifest receiver，属冗余，不报错即可）
 * - PACKAGE_ADDED（data scheme 限定本包）：安装完成后
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"

        const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"
        const val ACTION_LOCKED_BOOT_COMPLETED = "android.intent.action.LOCKED_BOOT_COMPLETED"
        const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        const val ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON"
        const val ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"
        const val ACTION_USER_PRESENT = "android.intent.action.USER_PRESENT"
        const val ACTION_SCREEN_ON = "android.intent.action.SCREEN_ON"
        const val ACTION_PACKAGE_ADDED = "android.intent.action.PACKAGE_ADDED"

        private val BOOT_ACTIONS = setOf(
            ACTION_BOOT_COMPLETED,
            ACTION_LOCKED_BOOT_COMPLETED,
            ACTION_QUICKBOOT_POWERON,
            ACTION_HTC_QUICKBOOT_POWERON,
            ACTION_MY_PACKAGE_REPLACED,
            ACTION_USER_PRESENT,
            ACTION_SCREEN_ON,
            ACTION_PACKAGE_ADDED
        )

        /** 需要作废家长会话的 action：断电重上电、快速开机、覆盖安装 */
        private val SESSION_CLEAR_ACTIONS = setOf(
            ACTION_BOOT_COMPLETED,
            ACTION_LOCKED_BOOT_COMPLETED,
            ACTION_QUICKBOOT_POWERON,
            ACTION_HTC_QUICKBOOT_POWERON,
            ACTION_MY_PACKAGE_REPLACED
        )

        /** 展示用的短 action 名，运行日志里别塞一长串包名 */
        fun shortAction(action: String): String = when (action) {
            ACTION_BOOT_COMPLETED -> "BOOT_COMPLETED"
            ACTION_LOCKED_BOOT_COMPLETED -> "LOCKED_BOOT_COMPLETED"
            ACTION_QUICKBOOT_POWERON, ACTION_HTC_QUICKBOOT_POWERON -> "QUICKBOOT_POWERON"
            ACTION_MY_PACKAGE_REPLACED -> "MY_PACKAGE_REPLACED"
            ACTION_USER_PRESENT -> "USER_PRESENT"
            ACTION_SCREEN_ON -> "SCREEN_ON"
            ACTION_PACKAGE_ADDED -> "PACKAGE_ADDED"
            else -> action
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in BOOT_ACTIONS) return

        // 自己包名的 PACKAGE_ADDED 只认本应用；别的应用安装也会广播给本接收器
        if (action == ACTION_PACKAGE_ADDED) {
            val pkg = intent.data?.schemeSpecificPart
            if (pkg != null && pkg != context.packageName) return
        }

        val ctx = context.applicationContext
        Log.i(TAG, "收到自启广播: $action")

        // 开机类广播一律作废家长会话：重启/覆盖安装后进设置必须重新验证 PIN。
        // 只认真正「断电重上电 / 快速开机 / 覆盖安装」这几种；SCREEN_ON、USER_PRESENT
        // 只是唤醒兜底，不该把家长刚验证过的 120 秒会话清掉。
        if (action in SESSION_CLEAR_ACTIONS) {
            try {
                PinStore.clearParentSession(ctx)
            } catch (t: Throwable) {
                Log.w(TAG, "清除家长会话失败: ${t.message}")
            }
        }

        // ---------------------------------------------------------------- 第一步：先拉起服务
        // 这一步必须在任何磁盘 I/O 之前：广播窗口一旦被记账逻辑吃掉，服务就起不来了。
        var launchOk = false
        if (Settings.enabled) {
            launchOk = GuardService.startFromBoot(ctx)
            // 心跳闹钟 + 开机后 10s/30s/60s 三次存活自检（由闹钟派发，
            // 即使服务随后被 ROM 杀掉，自检广播也会回来把它重新拉起）
            GuardKeeper.schedule(ctx)
            GuardKeeper.scheduleBootChecks(ctx)
            // 第三条兜底：JobScheduler 持久任务
            GuardJobService.schedule(ctx)
            // 改造项 ③：开机是最值得自愈的时刻。这里同步做（只读一次 secure settings），
            // 因为开机广播被拦是常态，能进来就说明设备对自启相对友好，优先把握这一次机会
            GuardRepair.ensureAndHeal(ctx, "开机广播")
            Log.i(TAG, "守护启动结果=$launchOk")
        } else {
            Log.i(TAG, "守护未开启，跳过启动")
        }

        // ---------------------------------------------------------------- 第二步：记账丢后台
        // goAsync 让广播窗口在 finish() 时才关闭；耗时逻辑全部放在这里，
        // 主线程（onReceive 所在线程）立刻返回，不会触发广播 ANR。
        val pending = goAsync()
        Thread({
            try {
                recordRebootRecovery(ctx, action, launchOk)
            } catch (t: Throwable) {
                Log.e(TAG, "自启记账失败", t)
            } finally {
                try {
                    pending.finish()
                } catch (t: Throwable) {
                    // finish 失败（进程即将退出等）不影响已完成的启动动作
                }
            }
        }, "boot-receiver-async").apply { isDaemon = true }.start()
    }

    /**
     * 断电恢复记账 + 自启可观测字段落盘。
     *
     * 全部在后台线程执行：读状态、数开机次数、写统计都涉及磁盘。
     */
    private fun recordRebootRecovery(ctx: Context, action: String, launchOk: Boolean) {
        // 可观测字段：设置页「开机自启」那一行就靠它判断是 ROM 没派发还是应用没起来
        Settings.recordBootBroadcast(action, launchOk)
        RunLog.init(ctx)
        RunLog.add(
            "Boot",
            "收到 ${shortAction(action)}，守护启动=${if (launchOk) "成功" else "失败"}（累计 ${Settings.bootBroadcastCount} 次）"
        )

        // 断电时正好有一道题没答完：只统计、不惩罚、不改题目，由服务延迟恢复原题
        val state = StateStore.load()
        val bootCount = BootInfo.count()
        val rebooted = state.lastBootCount >= 0 && bootCount >= 0 && bootCount != state.lastBootCount
        if (!rebooted) return

        if (state.pending) {
            state.powerCutDuringQuiz += 1
            Settings.recordPowerCut()
            Settings.recordRebootRecover()
            Log.i(TAG, "检测到断电重启，当前待答题目 id=${state.currentQuestionId}")
            RunLog.add("Boot", "断电重启时有一道题未答完，已保留原题：${state.currentQuestionId}")
        }
        state.lastBootCount = bootCount
        StateStore.save(state)
    }
}
