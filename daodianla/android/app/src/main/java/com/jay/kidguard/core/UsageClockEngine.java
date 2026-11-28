package com.jay.kidguard.core;

/**
 * 使用时长自动计时裁决（v2.2，纯函数，无 Android 依赖，可 JVM 单测）。
 *
 * 规则：
 *   - 只有「已解锁 + 屏幕亮 + 自动计时开关开启」才累计；
 *   - 到点/宵禁锁定期间不累计，且恢复时不补计锁定期间的时间；
 *   - 毫秒累加后再转秒，避免 200ms/1000=0 的整数除法归零回归；
 *   - 进程重建时按落盘状态恢复，异常 delta 一律丢弃。
 */
public final class UsageClockEngine {

    /** 服务计时周期：1 秒。 */
    public static final long TICK_MS = 1000L;
    /** 异常跳变保护上限：超过 3 秒的 delta 视为进程挂起，不计入使用时长。 */
    public static final long MAX_DELTA_MS = 3000L;

    private UsageClockEngine() {}

    /** 是否处于自动计时状态。仅亮屏未解锁（锁屏界面）不计。 */
    public static boolean tracking(boolean userPresent, boolean screenOn, boolean autoTrackEnabled) {
        return autoTrackEnabled && userPresent && screenOn;
    }

    /**
     * 本次 tick 可累计的毫秒数。
     * 不满足计时条件或 delta 异常（<0 / >3s）返回 0。
     */
    public static long tickDelta(boolean tracking, boolean blocked,
                                 long nowElapsedMs, long lastElapsedMs) {
        if (!tracking || blocked) return 0L;
        long delta = nowElapsedMs - lastElapsedMs;
        if (delta < 0 || delta > MAX_DELTA_MS) return 0L;
        return delta;
    }

    /** 毫秒累加，先累加再除秒的口径由 DailyLimitEngine.accumulateSeconds 负责。 */
    public static long accumulate(long usedMs, long deltaMs) {
        long base = Math.max(0L, usedMs);
        return deltaMs > 0 ? base + deltaMs : base;
    }

    /** 日上限到点：capSec + extSec 之和为有效上限（与 v2.1 口径一致）。 */
    public static boolean shouldLock(long usedMs, long capSec, long extSec) {
        long effectiveMs = (Math.max(0L, capSec) + Math.max(0L, extSec)) * 1000L;
        return effectiveMs > 0 && usedMs >= effectiveMs;
    }

    /** 是否应处于阻断态：到点标记 / 宵禁标记 / 当前处于宵禁时段，任一成立即阻断。 */
    public static boolean blocking(int nowMin, int curfewStartMin, int curfewEndMin,
                                   boolean curfewEnabled, boolean dueLock, boolean curfewArmed) {
        return dueLock || curfewArmed
                || (curfewEnabled && CurfewEngine.isCurfew(nowMin, curfewStartMin, curfewEndMin));
    }
}
