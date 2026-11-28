package com.jay.kidguard.core;

import java.util.Calendar;

/**
 * 宵禁系统闹钟调度（纯函数部分可单测，无 Android 依赖）。
 *
 * 设计目的：把「22 点到点锁屏」从「依赖 App 进程存活的轮询」改成「注册到系统 AlarmManager
 * 的精确闹钟」。进程被杀（划卡片/内存回收）后，系统仍会在到点时唤醒本 App 的广播接收器。
 *
 * 本类只负责计算「下一次宵禁开始时刻」的纯逻辑；真正的 setExact 在 CurfewAlarm 里做。
 */
public final class CurfewAlarmScheduler {

    private CurfewAlarmScheduler() {}

    /** 一天毫秒数（保守用 24h，避开夏令时区域问题；目标机型中国大陆无 DST）。 */
    static final long DAY_MS = 24L * 60 * 60 * 1000;

    /**
     * 计算从 nowMs 起、下一次宵禁开始（startMin）的绝对时刻（毫秒 epoch）。
     * - 若 nowMs 严格早于今天 startMin：返回今天 startMin；
     * - 否则返回明天 startMin（今天这次已过）。
     * - 保证返回值严格大于 nowMs（不返回过去时刻，避免 AlarmManager 立即反复触发）。
     */
    public static long nextTriggerMs(long nowMs, int startMin) {
        int s = ((startMin % 1440) + 1440) % 1440;
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(nowMs);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        long todayStart = cal.getTimeInMillis() + s * 60_000L;
        if (nowMs < todayStart) return todayStart;
        return todayStart + DAY_MS;
    }

    /** 距今多少毫秒（供 AlarmManager 使用；永不为负）。 */
    public static long delayFromNow(long nowMs, int startMin) {
        long next = nextTriggerMs(nowMs, startMin);
        return Math.max(0L, next - nowMs);
    }
}
