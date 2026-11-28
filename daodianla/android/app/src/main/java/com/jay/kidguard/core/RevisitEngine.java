package com.jay.kidguard.core;

/**
 * 超时复访强化考核引擎（纯函数，无 Android 依赖）。
 *
 * 需求（用户 2026-11-20）：
 *   - 当日累计使用超过 1 小时，或停用半小时后再次想使用
 *   - 进入「每 5 分钟弹一道题」的强化考核模式（比常规更严的弹题频率）
 *
 * 设计：
 *   - 常规间隔 = 5 分钟/题（沿用 QUIZ_INTERVAL_REAL_MS）
 *   - 强化间隔 = 5 分钟/题（用户指定，与常规相同频率，但在超时/复访场景强制启用，
 *     且不受家长 PIN 追加豁免影响——追加只解除日上限锁屏，不关闭强化考核）
 *   - 复访判定：距上次结束使用 >= 30 分钟
 *   - 超时判定：当日累计使用 >= 60 分钟
 *
 * 纯函数，便于单测覆盖边界（59/60 分钟、29/30 分钟）。
 */
public final class RevisitEngine {

    /** 超时阈值：当日累计 60 分钟 */
    public static final long OVERTIME_MIN = 60L;
    /** 复访阈值：停用 30 分钟 */
    public static final long REVISIT_GAP_MIN = 30L;
    /** 强化考核弹题间隔：5 分钟 */
    public static final long REINFORCED_QUIZ_INTERVAL_MIN = 5L;

    private RevisitEngine() {}

    /**
     * 是否因「当日累计超时」进入强化考核。
     * @param dailyUsedSec 当日累计使用秒数
     */
    public static boolean overtimeReached(long dailyUsedSec) {
        return dailyUsedSec >= OVERTIME_MIN * 60L;
    }

    /**
     * 是否因「停用后复访」进入强化考核。
     * @param gapMs 距上次结束使用的毫秒数（首次使用传 Long.MAX_VALUE 或有效大值）
     */
    public static boolean revisitReached(long gapMs) {
        return gapMs >= REVISIT_GAP_MIN * 60L * 1000L;
    }

    /** 综合判定：满足任一条件即触发强化考核。 */
    public static boolean shouldReinforce(long dailyUsedSec, long gapMs) {
        return overtimeReached(dailyUsedSec) || revisitReached(gapMs);
    }

    /**
     * 当前应采用的弹题间隔（毫秒）。
     * @param reinforcing 是否处于强化考核
     * @param normalIntervalMs 常规间隔（真实 5 分钟 / 演示 5 秒）
     * @param demoMode 演示模式（强化间隔也加速为 5 秒，便于真机验证）
     */
    public static long quizIntervalMs(boolean reinforcing, long normalIntervalMs, boolean demoMode) {
        if (!reinforcing) return normalIntervalMs;
        return demoMode ? 5_000L : REINFORCED_QUIZ_INTERVAL_MIN * 60L * 1000L;
    }
}
