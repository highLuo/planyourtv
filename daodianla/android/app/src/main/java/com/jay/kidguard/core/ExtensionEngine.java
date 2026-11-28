package com.jay.kidguard.core;

/**
 * 答题延长额度引擎（纯函数，无 Android 依赖）。v2.0 管控增强。
 *
 * 规则（用户 2026-11-20 确认）：
 *   - 答对一次题 -> 使用时长延长 5 分钟；
 *   - 每天最多延长 4 次，共 20 分钟；满 4 次后不再延长，转家长解锁；
 *   - 满 20 分钟后家长 PIN 解锁一次 -> 追加 15 分钟（不限次数）。
 *   - 每次延长额度与当日日期绑定，跨日清零（调用方按 day_key 重置 count）。
 */
public final class ExtensionEngine {

    public static final int GRANT_MIN_PER_CORRECT = 5;      // 每次答对延长分钟
    public static final int MAX_EXTEND_COUNT = 4;           // 每天最大延长次数
    public static final int CAP_MIN = GRANT_MIN_PER_CORRECT * MAX_EXTEND_COUNT; // 20 分钟封顶
    public static final int PARENT_UNLOCK_GRANT_MIN = 15;   // 满额后家长 PIN 解锁追加分钟
    public static final long MIN_PER_SEC = 60L;

    /** 延长判定结果。 */
    public static final class Status {
        public final int usedCount;
        public final int maxCount;
        public final long extensionSec;
        public final boolean capReached;      // 是否已满 4 次 20 分钟
        public final boolean canExtend;       // 是否还能再延长

        public Status(int usedCount, int maxCount, long extensionSec) {
            this.usedCount = usedCount;
            this.maxCount = maxCount;
            this.extensionSec = extensionSec;
            this.capReached = usedCount >= maxCount;
            this.canExtend = usedCount < maxCount;
        }
    }

    private ExtensionEngine() {}

    /** 是否还能延长（未达 4 次）。 */
    public static boolean canExtend(int usedCount) {
        return usedCount < MAX_EXTEND_COUNT;
    }

    /** 是否已满额（>=4 次，即 20 分钟）。 */
    public static boolean isCapReached(int usedCount) {
        return usedCount >= MAX_EXTEND_COUNT;
    }

    /** 单次延长秒数。 */
    public static long grantSeconds() {
        return GRANT_MIN_PER_CORRECT * MIN_PER_SEC;
    }

    /** 答对一次后的新累计（次数+1，秒数+300）。满额后调用方不应再调用本方法。 */
    public static Status applyCorrect(int usedCountBefore, long extensionSecBefore) {
        if (!canExtend(usedCountBefore)) {
            return new Status(usedCountBefore, MAX_EXTEND_COUNT, extensionSecBefore);
        }
        int usedAfter = usedCountBefore + 1;
        long secAfter = extensionSecBefore + grantSeconds();
        return new Status(usedAfter, MAX_EXTEND_COUNT, secAfter);
    }

    /** 家长 PIN 解锁一次追加的秒数（不限次数）。 */
    public static long parentUnlockGrantSeconds() {
        return PARENT_UNLOCK_GRANT_MIN * MIN_PER_SEC;
    }

    /** 完整状态视图。 */
    public static Status evaluate(int usedCount, long extensionSec) {
        return new Status(usedCount, MAX_EXTEND_COUNT, extensionSec);
    }

    /** 跨日清零：返回新的次数与秒数均为 0 的视图。 */
    public static Status resetForNewDay() {
        return new Status(0, MAX_EXTEND_COUNT, 0L);
    }
}
