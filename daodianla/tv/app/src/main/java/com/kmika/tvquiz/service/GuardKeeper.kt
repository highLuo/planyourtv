package com.kmika.tvquiz.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.kmika.tvquiz.core.IconHider
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings

/**
 * 守护保活心跳。
 *
 * 真机（小米电视）实测问题：答对收窗后，App 没有任何可见界面，前台服务会被
 * 电视 ROM 的省电策略回收，[GuardService] 的每秒 tick 随之消失，
 * 表现就是「停在任何界面都不再弹题，设的 10 秒也不弹」。
 * START_STICKY 在电视 ROM 上并不可靠，所以这里再加一层系统闹钟心跳：
 * 每分钟唤醒一次，发现守护没在跑（或 tick 停了）就重新拉起。
 */
object GuardKeeper {

    const val ACTION_HEARTBEAT = "com.kmika.tvquiz.action.HEARTBEAT"

    /** 开机后三次存活自检的广播 action */
    const val ACTION_BOOT_CHECK = "com.kmika.tvquiz.action.BOOT_CHECK"

    /** 自检序号（1/2/3），用于日志区分 */
    const val EXTRA_INDEX = "check_index"

    /** 心跳周期（分钟级，够快恢复到秒级体验，又不至于太耗电） */
    private const val INTERVAL_MS = 60_000L

    /** tick 超过这么久没更新，就认为守护已经僵住 */
    private const val STALE_MS = 150_000L

    private const val PREF = "guard_keeper"
    private const val KEY_TICK_AT = "last_tick_at"

    /** 连续自愈失败次数：图标隐藏时这是判断「家长即将被关在门外」的唯一依据 */
    private const val KEY_HEAL_FAIL = "heal_fail_count"

    /** 连续 3 次心跳（约 3 分钟）都拉不起守护，就认为被 ROM 彻底封死 */
    private const val MAX_HEAL_FAIL = 3

    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = pending(ctx)
        val triggerAt = SystemClock.elapsedRealtime() + INTERVAL_MS
        try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    !am.canScheduleExactAlarms() ->
                    // 没有精确闹钟权限时退化：不精确但依然能唤醒，保活不需要秒级精度
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)

                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                    // setExactAndAllowWhileIdle 是 API 23 起才有的方法
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)

                else ->
                    // API 22（Android 5.1.1）没有 Doze，既没有 AllowWhileIdle 系列方法，
                    // 也不存在精确闹钟权限；用 API 19 起就有的 setExact 即可达到同样精度。
                    am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        } catch (t: Throwable) {
            try {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } catch (e: Throwable) {
                RunLog.add("Keeper", "心跳调度失败：${e.message}")
            }
        }
    }

    /**
     * 开机后 10s / 30s / 60s 三次服务存活自检。
     *
     * 为什么用闹钟而不是服务里的 Handler：服务若被 ROM 在开机头一分钟里杀掉，
     * 服务里的 Handler 跟着一起消失，自检根本不会执行。闹钟属于系统，进程死了照样派发，
     * 每次自检回来发现服务不在就重新拉起——这才是真正有用的「三次自检」。
     */
    fun scheduleBootChecks(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val delays = longArrayOf(10_000L, 30_000L, 60_000L)
        delays.forEachIndexed { i, delay ->
            val triggerAt = SystemClock.elapsedRealtime() + delay
            val pi = bootCheckPending(ctx, i + 1)
            try {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        !am.canScheduleExactAlarms() ->
                        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)

                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                        am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)

                    else ->
                        am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } catch (t: Throwable) {
                try {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } catch (e: Throwable) {
                    RunLog.add("Keeper", "开机自检#$i 调度失败：${e.message}")
                }
            }
        }
    }

    private fun bootCheckPending(ctx: Context, index: Int): PendingIntent {
        val intent = Intent(ctx, BootCheckReceiver::class.java)
            .setAction(ACTION_BOOT_CHECK)
            .putExtra(EXTRA_INDEX, index)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getBroadcast(ctx, 1100 + index, intent, flags)
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            am.cancel(pending(ctx))
        } catch (t: Throwable) {
        }
    }

    private fun pending(ctx: Context): PendingIntent {
        val intent = Intent(ctx, HeartbeatReceiver::class.java).setAction(ACTION_HEARTBEAT)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getBroadcast(ctx, 1001, intent, flags)
    }

    /** 每个 tick 调一次 */
    fun markTick(ctx: Context) {
        lastTickAt = System.currentTimeMillis()
        tickCounter++
        if (tickCounter % 5 == 0) {
            try {
                ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putLong(KEY_TICK_AT, lastTickAt).apply()
            } catch (t: Throwable) {
            }
        }
    }

    @Volatile
    private var tickCounter = 0

    @Volatile
    var lastTickAt: Long = 0L
        private set

    fun persistedTickAt(ctx: Context): Long = try {
        maxOf(
            lastTickAt,
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong(KEY_TICK_AT, 0L)
        )
    } catch (t: Throwable) {
        lastTickAt
    }

    /** 守护是否已经停止工作（进程被杀 / tick 僵死） */
    fun isStale(ctx: Context): Boolean {
        val last = persistedTickAt(ctx)
        if (last <= 0L) return true
        return System.currentTimeMillis() - last > STALE_MS
    }

    /** 心跳里做的事：续期 + 该拉就拉 + 入口保护 */
    fun selfHeal(ctx: Context, trigger: String, countFailure: Boolean = true) {
        schedule(ctx)
        if (!Settings.enabled) return
        // 改造项 ③：心跳是「进程还活着」的最高频时机，顺手做一次幂等自愈
        // （同步通道登记 10 分钟节流、无障碍补回 60 秒节流，都压在 GuardRepair 内部，
        //  这里不需要再判一次，避免两处节流互相打架）
        GuardRepair.ensureAndHeal(ctx, trigger)
        val running = GuardService.isRunning
        val stale = isStale(ctx)
        if (!running || stale) {
            RunLog.add(
                "Keeper",
                "$trigger 发现守护未运行(running=$running, stale=$stale)，重新拉起"
            )
            GuardService.start(ctx)
            if (countFailure) onHealFailed(ctx, trigger)
        } else {
            RunLog.add("Keeper", "$trigger 守护运行中")
            if (countFailure) resetHealFail(ctx)
        }
    }

    /**
     * 自愈失败计数 + 入口保护（1.0.18）。
     *
     * 图标隐藏后，家长的全部入口（长按 MENU / 通知栏）都挂在守护进程上：
     * 守护一旦被 ROM 彻底封死拉不起来，就等于把家长关在门外，且再也进不了设置页。
     * 所以这里做最后一道保险——连续 [MAX_HEAL_FAIL] 次心跳都拉不起守护，
     * 就主动把桌面图标放回来，宁可防护降级也不能锁死入口。
     */
    private fun onHealFailed(ctx: Context, trigger: String) {
        val sp = runCatching { ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE) }.getOrNull() ?: return
        val fail = sp.getInt(KEY_HEAL_FAIL, 0) + 1
        sp.edit().putInt(KEY_HEAL_FAIL, fail).apply()
        if (fail < MAX_HEAL_FAIL) {
            RunLog.add("Keeper", "$trigger 自愈失败第 $fail 次，继续重试")
            return
        }
        // 1.0.18：隐藏桌面图标已移除，桌面入口恒可见，自愈失败不会再造成「家长被关在门外」，
        // 这里只如实记录，便于家长在状态页看到守护被 ROM 拦了几次。
        sp.edit().putInt(KEY_HEAL_FAIL, 0).apply()
        RunLog.add(
            "Keeper",
            "$trigger 连续 $fail 次拉不起守护。桌面图标正常可见，可直接打开 App 手动启动守护；" +
                "若反复失败，请检查系统自启动管理 / 无障碍守护通道"
        )
    }

    private fun resetHealFail(ctx: Context) {
        runCatching {
            val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            if (sp.getInt(KEY_HEAL_FAIL, 0) != 0) sp.edit().putInt(KEY_HEAL_FAIL, 0).apply()
        }
    }
}

class HeartbeatReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        RunLog.init(ctx)
        GuardKeeper.selfHeal(ctx, "心跳")
    }
}

/**
 * 开机后 10s / 30s / 60s 三次存活自检的接收者。
 *
 * 每次回来都做三件事：记日志（家长能在设置页直接看到服务到底活没活）、
 * 续期心跳、按需重启守护。服务已经被杀掉时，这条广播就是把它拉回来的那根绳。
 */
class BootCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        val index = intent?.getIntExtra(GuardKeeper.EXTRA_INDEX, 0) ?: 0
        RunLog.init(ctx)
        val running = GuardService.isRunning
        RunLog.add("Boot", "开机自检#$index：守护${if (running) "存活" else "已消失"}（pid=${android.os.Process.myPid()}）")
        // 开机自检走独立的三次重试节奏，不计入心跳失败计数，避免开机首分钟误判
        GuardKeeper.selfHeal(ctx, "开机自检#$index", countFailure = false)
    }
}
