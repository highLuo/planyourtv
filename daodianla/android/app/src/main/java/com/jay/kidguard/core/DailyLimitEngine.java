package com.jay.kidguard.core;

/**
 * 日时长上限裁决（纯函数）。设计文档 v0.5 §2/D8/D10：
 *   - 工作日上限 60 分钟，节假日 240 分钟
 *   - 达上限 -> DAILY_LIMIT_REACHED，需家长 PIN 追加（默认 15 分钟）
 *   - 跨自然日 00:00 清零（调用方按本地日期切换 date 参数）
 *   - 暂停/冷却不计入（usedSec 由调用方用单调时钟累计）
 */
public final class DailyLimitEngine {

    public static final class Status {
        public final boolean overLimit;
        public final int capMin;
        public final long usedSec;
        public final String dayType;

        public Status(boolean overLimit, int capMin, long usedSec, String dayType) {
            this.overLimit = overLimit;
            this.capMin = capMin;
            this.usedSec = usedSec;
            this.dayType = dayType;
        }
    }

    private DailyLimitEngine() {}

    public static int capMinutes(boolean holiday, int weekdayCap, int holidayCap, boolean custom, int customCap) {
        if (custom && customCap > 0) return customCap;       // 家长定制优先
        return holiday ? holidayCap : weekdayCap;
    }

    public static Status evaluate(long usedSec, boolean holiday,
                                  int weekdayCap, int holidayCap,
                                  boolean custom, int customCap,
                                  long extensionSec, String dayType) {
        int cap = capMinutes(holiday, weekdayCap, holidayCap, custom, customCap);
        long effectiveCapSec = (long) cap * 60L + extensionSec;
        return new Status(usedSec >= effectiveCapSec, cap, usedSec, dayType);
    }

    /** 跨日清零：日期变化时 usedSec 归零、extensionSec 归零。 */
    public static boolean isNewDay(String today, String lastDate) {
        return lastDate == null || !today.equals(lastDate);
    }

    /**
     * 毫秒累计 -> 秒（供 UI 每 tick 调用）。
     * 注意：必须先累加毫秒再除1000；若每 tick(如200ms)直接 delta/1000 会因整数除法恒为0，
     * 导致每日计时永不增长。此函数集中转换，避免该回归。
     */
    public static long accumulateSeconds(long totalMs) {
        return Math.max(0, totalMs) / 1000L;
    }
}
