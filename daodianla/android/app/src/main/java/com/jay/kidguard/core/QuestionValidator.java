package com.jay.kidguard.core;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 题库导入校验（纯函数）。设计文档 §4.1 I2 / §7：
 *   - answer_index 越界 -> 拒绝并给出行号
 *   - 选项重复 -> 拒绝
 *   - 知识点为空 -> 拒绝
 *   - 题型 v1 仅 choice / judge
 */
public final class QuestionValidator {

    public static final class Question {
        public final String id;
        public final String knowledgePoint;
        public final String type;
        public final List<String> options;
        public final int answerIndex;
        public final int lineNo;

        public Question(String id, String knowledgePoint, String type, List<String> options,
                        int answerIndex, int lineNo) {
            this.id = id;
            this.knowledgePoint = knowledgePoint;
            this.type = type;
            this.options = options;
            this.answerIndex = answerIndex;
            this.lineNo = lineNo;
        }
    }

    public static final class ValidationResult {
        public final boolean ok;
        public final int lineNo;      // 出错行号（1基），ok 时为 0
        public final String reason;

        private ValidationResult(boolean ok, int lineNo, String reason) {
            this.ok = ok; this.lineNo = lineNo; this.reason = reason;
        }
        public static ValidationResult pass() { return new ValidationResult(true, 0, ""); }
        public static ValidationResult fail(int line, String reason) { return new ValidationResult(false, line, reason); }
    }

    private QuestionValidator() {}

    public static ValidationResult validate(Question q) {
        if (q.knowledgePoint == null || q.knowledgePoint.trim().isEmpty())
            return ValidationResult.fail(q.lineNo, "知识点为空");
        if (!"choice".equals(q.type) && !"judge".equals(q.type))
            return ValidationResult.fail(q.lineNo, "题型不支持: " + q.type);
        if (q.options == null || q.options.size() < 2)
            return ValidationResult.fail(q.lineNo, "选项少于2个");
        if (q.answerIndex < 0 || q.answerIndex >= q.options.size())
            return ValidationResult.fail(q.lineNo, "答案索引越界: " + q.answerIndex);
        Set<String> seen = new HashSet<>();
        for (String opt : q.options) {
            String key = opt == null ? "" : opt.trim();
            if (key.isEmpty() || !seen.add(key))
                return ValidationResult.fail(q.lineNo, "选项为空或重复: " + key);
        }
        return ValidationResult.pass();
    }

    /** 下发给孩子的题目视图：绝不含 answer_index（防抓包读答案）。 */
    public static final class QuestionView {
        public final String id;
        public final String knowledgePoint;
        public final String type;
        public final List<String> options;
        public final String stem;
        public QuestionView(String id, String knowledgePoint, String type, List<String> options, String stem) {
            this.id = id; this.knowledgePoint = knowledgePoint; this.type = type;
            this.options = options; this.stem = stem;
        }
    }

    public static QuestionView toChildView(Question q, String stem) {
        return new QuestionView(q.id, q.knowledgePoint, q.type, q.options, stem);
    }
}
