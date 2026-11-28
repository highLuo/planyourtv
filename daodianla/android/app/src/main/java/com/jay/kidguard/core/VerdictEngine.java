package com.jay.kidguard.core;

/**
 * 判题裁决引擎（纯函数，无 Android 依赖）。
 *
 * v2.0 规则（用户 2026-11-20 确认，见 docs/09-control-v2-design.md）：
 *   - 答对 -> RESUME_WITH_EXTENSION（放行 + 延长 5 分钟，最多 4 次/20 分钟）
 *   - 答错 -> STOP_USAGE（立即停止使用，须家长 PIN 解锁，无孩子端恢复入口）
 *   - 满 4 次后答对 -> CAP_REACHED（不再延长，转家长解锁页）
 * 答错绝不产生 RESUME。旧版 NEXT_SAME_POINT / COOLDOWN_10MIN 保留为兼容常量但新流程不再默认触发。
 */
public final class VerdictEngine {

    public enum Action {
        RESUME_WITH_EXTENSION,  // 答对：放行并延长 5 分钟
        CAP_REACHED,            // 已延长满 4 次/20 分钟：转家长解锁
        STOP_USAGE,             // 答错：停止使用，须家长 PIN
        RESUME_COUNTDOWN,       // [兼容保留] 旧规则：答对立即放行
        NEXT_SAME_POINT,        // [兼容保留] 旧规则：答错换题继续
        COOLDOWN_10MIN          // [兼容保留] 旧规则：冷却 10 分钟
    }

    public static final class Verdict {
        public final String questionId;
        public final boolean correct;
        public final int wrongCount;
        public final int wrongLimit;
        public final Action action;
        public final int cooldownMin;
        public final String knowledgePoint;
        public final boolean extendGranted;   // 本次是否授予延长
        public final long extendSeconds;      // 本次授予秒数（0 表示未授予）

        public Verdict(String questionId, boolean correct, int wrongCount, int wrongLimit,
                       Action action, int cooldownMin, String knowledgePoint,
                       boolean extendGranted, long extendSeconds) {
            this.questionId = questionId;
            this.correct = correct;
            this.wrongCount = wrongCount;
            this.wrongLimit = wrongLimit;
            this.action = action;
            this.cooldownMin = cooldownMin;
            this.knowledgePoint = knowledgePoint;
            this.extendGranted = extendGranted;
            this.extendSeconds = extendSeconds;
        }
    }

    private VerdictEngine() {}

    /**
     * v2 判定：答对延长、答错停止。
     *
     * @param usedExtensionCount 当日此前已延长次数
     * @param correct 是否答对
     */
    public static Verdict judgeV2(String questionId, boolean correct, int wrongCountBefore,
                                  String knowledgePoint, int usedExtensionCount) {
        if (correct) {
            int wrongAfter = wrongCountBefore; // 答对保留错误计数（审计用）
            if (ExtensionEngine.canExtend(usedExtensionCount)) {
                return new Verdict(questionId, true, wrongAfter, 0,
                        Action.RESUME_WITH_EXTENSION, 0, knowledgePoint,
                        true, ExtensionEngine.grantSeconds());
            }
            // 已满 4 次 -> 不再延长，转家长解锁
            return new Verdict(questionId, true, wrongAfter, 0,
                    Action.CAP_REACHED, 0, knowledgePoint, false, 0L);
        }
        // 答错 -> 立即停止使用
        return new Verdict(questionId, false, wrongCountBefore + 1, 0,
                Action.STOP_USAGE, 0, knowledgePoint, false, 0L);
    }

    /** v1 兼容判定（保留供旧流程/回归测试，不用于 v2 主流程）。 */
    public static Verdict judge(String questionId, boolean correct, int wrongCountBefore,
                                int wrongLimit, int cooldownMin, String knowledgePoint) {
        if (wrongLimit < 0) throw new IllegalArgumentException("wrongLimit must be >= 0");
        if (cooldownMin < 0) throw new IllegalArgumentException("cooldownMin must be >= 0");
        if (correct) {
            return new Verdict(questionId, true, wrongCountBefore, wrongLimit,
                    Action.RESUME_COUNTDOWN, 0, knowledgePoint, false, 0L);
        }
        int wrongAfter = wrongCountBefore + 1;
        if (wrongAfter > wrongLimit) {
            return new Verdict(questionId, false, wrongAfter, wrongLimit,
                    Action.COOLDOWN_10MIN, cooldownMin, knowledgePoint, false, 0L);
        }
        return new Verdict(questionId, false, wrongAfter, wrongLimit,
                Action.NEXT_SAME_POINT, 0, knowledgePoint, false, 0L);
    }

    /** 冷却结束后错误计数清零（v1 兼容）。 */
    public static int resetAfterCooldown() {
        return 0;
    }
}
