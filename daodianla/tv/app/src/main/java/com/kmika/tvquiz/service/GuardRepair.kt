package com.kmika.tvquiz.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.kmika.tvquiz.core.Settings

/**
 * 自愈总闸（改造项 ③）：把「同步通道登记」和「无障碍补回」合成一个幂等入口。
 *
 * 四个调用点共用它，避免每个地方各写一份节流与异常处理：
 * - [com.kmika.tvquiz.App.onCreate]（进程起来）
 * - [BootReceiver]（开机广播 / 覆盖安装）
 * - [GuardKeeper]（心跳自愈）
 * - [GuardAccessibilityService.onServiceConnected]（系统 bind 无障碍）
 *
 * 幂等由内部节流保证：
 * - 同步通道登记：10 分钟内不重复（[GuardSyncSetup] 内部节流）
 * - 无障碍补回：60 秒内不重复；未授权时 [PermissionHealer] 会直接返回，静默跳过
 */
object GuardRepair {

    private const val TAG = "GuardRepair"

    /** 无障碍补回的最小间隔：写系统设置是 IPC，不必每秒都来一次 */
    private const val HEAL_GAP_MS = 60_000L

    @Volatile
    private var lastHealAt = 0L

    /**
     * 幂等自愈。任意线程可调。
     *
     * @param trigger 触发来源，只用于运行日志，便于真机排查是哪条通道把人拉起来的
     * @param force   true 表示忽略节流（设置页手动自检、开机后的首次自愈用）
     */
    fun ensureAndHeal(ctx: Context, trigger: String, force: Boolean = false) {
        val app = ctx.applicationContext
        try {
            GuardSyncSetup.ensure(app, force)
        } catch (t: Throwable) {
            Log.w(TAG, "同步通道登记异常: ${t.message}")
        }
        heal(app, trigger, force)
    }

    /** 只做无障碍补回（同步通道另行登记） */
    fun heal(ctx: Context, trigger: String, force: Boolean = false) {
        val app = ctx.applicationContext
        if (!Settings.enabled) return
        val now = SystemClock.elapsedRealtime()
        if (!force && lastHealAt > 0L && now - lastHealAt < HEAL_GAP_MS) return
        lastHealAt = now
        try {
            PermissionHealer.heal(app, trigger)
        } catch (t: Throwable) {
            Log.w(TAG, "无障碍补回异常: ${t.message}")
        }
    }
}
