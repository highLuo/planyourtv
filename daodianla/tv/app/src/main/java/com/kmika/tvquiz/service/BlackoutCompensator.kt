package com.kmika.tvquiz.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings
import com.kmika.tvquiz.core.StateStore

/**
 * 进程被杀期间的观看时长补算（改造项 ⑩）。
 *
 * ## 问题
 *
 * 守护每秒累加观看时长，但电视 ROM 杀掉进程的那段时间里 tick 根本不跑。
 * 孩子只要把 App 拖到清理器里一次，看两小时视频都可能不再弹题——
 * 这是真机上最常见、也最容易被孩子发现的口子。
 *
 * ## 为什么不用「墙上时钟差」
 *
 * `System.currentTimeMillis()` 会把待机、休眠、改系统时间全都算成观看，
 * 家长半夜关电视，第二天开机直接一串弹题，体验极差。
 *
 * 这里取两个单调时钟的**较小值**：
 * - `elapsedRealtime()`：包含深睡时间（设备待机也在走）
 * - `uptimeMillis()`：不包含深睡时间
 *
 * 取 min 就自然剔除了深睡时段（深睡时 elapsedRealtime 走、uptimeMillis 不走，
 * 两者之差正是睡眠时长），剩下的差值才是「设备醒着但本进程没在 tick」的时长，
 * 也就是真的该补的部分。
 *
 * ## 上下界
 *
 * - 小于 [MIN_GAP_MS]（5s）：属于正常 tick 抖动 / 进程重启，不补；
 * - 大于 [MAX_GAP_MS]（10min）：多半是长待机或异常，不补（避免醒来直接弹题）。
 *
 * 补算只在「上次记录时确实在看视频」时才累加，且不超过当前设置的间隔。
 */
object BlackoutCompensator {

    private const val TAG = "BlackoutCompensator"

    private const val PREF = "guard_keeper"
    private const val KEY_ELAPSED = "gap_last_elapsed"
    private const val KEY_UPTIME = "gap_last_uptime"
    private const val KEY_WATCHING = "gap_last_watching"

    /** 可补算的最小时长：小于它视为正常抖动 */
    private const val MIN_GAP_MS = 5_000L

    /** 可补算的最大时长：超过视为待机/异常，不补 */
    private const val MAX_GAP_MS = 10 * 60_000L

    /** 每 N 个 tick 落盘一次即可（避免每秒写 prefs） */
    private var tickCounter = 0

    /** 每个 tick 调一次：记下两个单调时钟与「当时是否在看视频」 */
    fun markTick(ctx: Context, watching: Boolean) {
        tickCounter++
        if (tickCounter % 5 != 0) return
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putLong(KEY_ELAPSED, SystemClock.elapsedRealtime())
                .putLong(KEY_UPTIME, SystemClock.uptimeMillis())
                .putBoolean(KEY_WATCHING, watching)
                .apply()
        } catch (t: Throwable) {
            Log.w(TAG, "记录补算锚点失败: ${t.message}")
        }
    }

    /**
     * 进程重新起来时调用：把「进程不在的那段时间」补进本轮观看累计。
     *
     * @return 实际补进去的毫秒数（0 表示不补）
     */
    fun apply(ctx: Context): Long {
        if (!Settings.enabled) return 0L
        val sp = runCatching { ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE) }.getOrNull() ?: return 0L
        val lastElapsed = sp.getLong(KEY_ELAPSED, 0L)
        val lastUptime = sp.getLong(KEY_UPTIME, 0L)
        if (lastElapsed <= 0L || lastUptime <= 0L) {
            // 首次运行：只落锚点，不补
            markAnchor(ctx, watching = false)
            return 0L
        }
        val dElapsed = SystemClock.elapsedRealtime() - lastElapsed
        val dUptime = SystemClock.uptimeMillis() - lastUptime
        // 两个单调时钟取小：剔除深睡，只保留「设备醒着但进程没跑」的时长
        val gap = minOf(dElapsed, dUptime).coerceAtLeast(0L)
        val wasWatching = sp.getBoolean(KEY_WATCHING, false)
        // 立刻刷新锚点，避免重复补算
        markAnchor(ctx, watching = false)

        if (!wasWatching) return 0L
        if (gap < MIN_GAP_MS || gap > MAX_GAP_MS) {
            if (gap >= MIN_GAP_MS) {
                RunLog.add("补算", "进程中断 ${gap / 1000}s 超出可补范围（5s~10min），不补算")
            }
            return 0L
        }

        val state = StateStore.load()
        // 有待答题说明本轮未结，不补；补算也不能把累计顶到远超间隔
        if (state.pending) return 0L
        val interval = Settings.intervalMs
        val allowed = (interval - state.watchAccumMs).coerceAtLeast(0L)
        val add = minOf(gap, allowed)
        if (add <= 0L) return 0L
        state.watchAccumMs += add
        StateStore.save(state)
        RunLog.add(
            "补算",
            "进程中断 ${gap / 1000}s（elapsed=${dElapsed / 1000}s/uptime=${dUptime / 1000}s），补观看 ${add / 1000}s"
        )
        return add
    }

    private fun markAnchor(ctx: Context, watching: Boolean) {
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putLong(KEY_ELAPSED, SystemClock.elapsedRealtime())
                .putLong(KEY_UPTIME, SystemClock.uptimeMillis())
                .putBoolean(KEY_WATCHING, watching)
                .apply()
        } catch (t: Throwable) {
            Log.w(TAG, "刷新补算锚点失败: ${t.message}")
        }
    }
}
