package com.jay.kidguard.core;

/** 设备状态枚举（设计文档 v0.5 §4.2 O1；v2.0 管控增强新增停止/家长解锁态）。 */
public enum GuardState {
    IDLE,                       // 空闲/权限门禁未过
    COUNTDOWN,                  // 倒计时使用中
    QUIZ_LOCKED,                // 全屏答题锁（到点门禁）
    USAGE_STOPPED,              // v2: 答错后停止使用，须家长 PIN 解锁
    PARENT_UNLOCK_REQUIRED,     // v2: 延长满 20 分钟，须家长 PIN 解锁追加
    COOLDOWN_10MIN,             // [兼容] 累计答错>10，冷却10分钟
    DAILY_LIMIT_REACHED,        // 当日时长上限锁屏
    CURFEW_LOCKED,              // 最晚时间（宵禁）锁屏，仅允许通话/短信
    PAUSED,                     // 来电/后台暂停
    SESSION_END,                // 会话结束
    PARENT_OVERRIDE;            // 家长PIN强制解锁（写审计）

    /** 是否为锁屏态：这些状态孩子端不得有任何退出入口（设计文档不变式）。 */
    public boolean isLocked() {
        return this == QUIZ_LOCKED || this == USAGE_STOPPED || this == PARENT_UNLOCK_REQUIRED
                || this == COOLDOWN_10MIN || this == DAILY_LIMIT_REACHED || this == CURFEW_LOCKED;
    }
}
