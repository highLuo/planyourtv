package com.jay.kidguard.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 题库引擎（v2.3 批次2，纯函数，无 Android 依赖，可 JVM 单测）。
 * 借鉴 planyourtv quiz/QuizChallenge.kt + QuizLevel.kt + QuizWrongReviewLevelStore.kt。
 *
 * 硬约束（用户 2026-11-28 拍板 C）：
 *   - 判题与奖励规则不变：答错立即停止须家长 PIN；答对 +5 分钟、每天最多 4 次/20 分钟。
 *   - 本引擎只负责「题目/关卡/错题本」的数据组织与正确性，不触碰 VerdictEngine/ExtensionEngine。
 *   - 单选用 answerIndex，多选用 answerIndices（集合判等，顺序无关）。
 */
public final class QuestionBankEngine {

    /** 统一题目模型（兼容单选与多选）。 */
    public static final class Question {
        public final String id;
        public final String point;          // 知识点
        public final String stem;
        public final List<String> options;
        public final int answerIndex;       // 单选答案；多选时为 -1
        public final List<Integer> answerIndices; // 多选答案（升序）；单选时为空
        public final String explanation;    // 解析
        public final String subject;        // 学科
        public final int grade;             // 年级
        public final int difficulty;        // 1=简单 2=中等 3=困难（仅展示/选题，不改奖励）

        public Question(String id, String point, String stem, List<String> options,
                        int answerIndex, List<Integer> answerIndices, String explanation,
                        String subject, int grade, int difficulty) {
            this.id = id;
            this.point = point;
            this.stem = stem;
            this.options = options;
            this.answerIndex = answerIndex;
            this.answerIndices = answerIndices;
            this.explanation = explanation == null ? "" : explanation;
            this.subject = subject == null ? "" : subject;
            this.grade = grade;
            this.difficulty = difficulty;
        }

        /** 便利构造：单选。 */
        public static Question single(String id, String point, String stem, List<String> options,
                                      int answerIndex, String explanation, String subject, int grade) {
            return new Question(id, point, stem, options, answerIndex,
                    Collections.<Integer>emptyList(), explanation, subject, grade, 2);
        }

        /** 便利构造：多选。 */
        public static Question multi(String id, String point, String stem, List<String> options,
                                     List<Integer> answerIndices, String explanation, String subject, int grade) {
            return new Question(id, point, stem, options, -1,
                    answerIndices, explanation, subject, grade, 2);
        }

        public boolean isMultiple() { return answerIndices != null && !answerIndices.isEmpty(); }

        /** 正确答案索引集合（单选/多选统一）。 */
        public Set<Integer> correctIndices() {
            Set<Integer> set = new HashSet<>();
            if (isMultiple()) set.addAll(answerIndices);
            else if (answerIndex >= 0) set.add(answerIndex);
            return Collections.unmodifiableSet(set);
        }

        /** 判题：多选顺序无关，单选单值。注意——这是「是否答对」，不是 VerdictEngine 的奖励裁决。 */
        public boolean isCorrect(Set<Integer> chosen) {
            if (chosen == null || chosen.isEmpty()) return false;
            return chosen.equals(correctIndices());
        }

        /** 孩子视图：不含任何答案字段（防泄题）。 */
        public ChildView childView() {
            return new ChildView(id, point, stem, options, isMultiple());
        }
    }

    /** 下发给孩子的题目视图，绝不含答案。 */
    public static final class ChildView {
        public final String id;
        public final String point;
        public final String stem;
        public final List<String> options;
        public final boolean multiple;
        public ChildView(String id, String point, String stem, List<String> options, boolean multiple) {
            this.id = id; this.point = point; this.stem = stem; this.options = options; this.multiple = multiple;
        }
    }

    /** 关卡：N 题/轮，可按知识点/学科/年级筛选。 */
    public static final class Level {
        public final String id;
        public final String name;
        public final String pointFilter;     // null=全部
        public final String subjectFilter;   // null=全部
        public final int gradeFilter;        // 0=全部
        public final int size;               // 每轮题数

        public Level(String id, String name, String pointFilter, String subjectFilter, int gradeFilter, int size) {
            this.id = id; this.name = name; this.pointFilter = pointFilter;
            this.subjectFilter = subjectFilter; this.gradeFilter = gradeFilter; this.size = size;
        }
    }

    /** 从题库中按关卡筛选题（去重、打乱由调用方注入 seed 保证可复现）。 */
    public static List<Question> pick(Level level, List<Question> bank, long seed) {
        if (level == null || bank == null) return Collections.emptyList();
        List<Question> pool = new ArrayList<>();
        for (Question q : bank) {
            if (q == null) continue;
            if (level.pointFilter != null && !level.pointFilter.equals(q.point)) continue;
            if (level.subjectFilter != null && !level.subjectFilter.equals(q.subject)) continue;
            if (level.gradeFilter > 0 && level.gradeFilter != q.grade) continue;
            pool.add(q);
        }
        Collections.shuffle(pool, new java.util.Random(seed));
        int n = Math.min(level.size, pool.size());
        return new ArrayList<>(pool.subList(0, n));
    }

    /** 错题本：记录答错次数，答对后移除。 */
    public static final class WrongBook {
        private final java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();

        public void recordWrong(String id) {
            Integer c = counts.get(id);
            counts.put(id, c == null ? 1 : c + 1);
        }

        /** 答对后从错题本移除（planyourtv 设计）。返回是否确实移除。 */
        public boolean recordRight(String id) { return counts.remove(id) != null; }

        public int wrongCount(String id) { Integer c = counts.get(id); return c == null ? 0 : c; }
        public int size() { return counts.size(); }
        public java.util.Map<String, Integer> snapshot() {
            return Collections.unmodifiableMap(new java.util.LinkedHashMap<>(counts));
        }

        /** 从错题本题库选题（按答错次数降序，最近常错优先）。 */
        public List<Question> buildReviewRound(List<Question> bank, int size, long seed) {
            List<Question> pool = new ArrayList<>();
            for (Question q : bank) if (q != null && counts.containsKey(q.id)) pool.add(q);
            pool.sort((a, b) -> {
                int cmp = Integer.compare(wrongCount(b.id), wrongCount(a.id));
                return cmp != 0 ? cmp : a.id.compareTo(b.id);
            });
            Collections.shuffle(pool, new java.util.Random(seed));  // 同权重内打乱
            int n = Math.min(size, pool.size());
            return new ArrayList<>(pool.subList(0, n));
        }
    }

    /** 题库自检：返回非法题的错误描述列表（空=全合法）。 */
    public static List<String> validate(List<Question> bank) {
        List<String> errors = new ArrayList<>();
        if (bank == null) return errors;
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < bank.size(); i++) {
            Question q = bank.get(i);
            if (q == null) { errors.add("第" + (i + 1) + "题: null"); continue; }
            if (q.id == null || q.id.isEmpty()) errors.add("第" + (i + 1) + "题: id 为空");
            else if (!ids.add(q.id)) errors.add("重复 id: " + q.id);
            if (q.stem == null || q.stem.trim().isEmpty()) errors.add("题 " + q.id + ": 题干为空");
            if (q.options == null || q.options.size() < 2) errors.add("题 " + q.id + ": 选项少于2个");
            else {
                Set<String> opts = new HashSet<>();
                for (String o : q.options) {
                    if (o == null || o.trim().isEmpty()) errors.add("题 " + q.id + ": 空选项");
                    else if (!opts.add(o.trim())) errors.add("题 " + q.id + ": 重复选项 " + o);
                }
                if (q.isMultiple()) {
                    for (int idx : q.answerIndices) {
                        if (idx < 0 || idx >= q.options.size()) errors.add("题 " + q.id + ": 多选答案越界 " + idx);
                    }
                    if (q.answerIndices.size() < 2) errors.add("题 " + q.id + ": 多选题答案少于2个");
                } else if (q.answerIndex < 0 || q.answerIndex >= q.options.size()) {
                    errors.add("题 " + q.id + ": 单选答案越界 " + q.answerIndex);
                }
            }
        }
        return errors;
    }
}
