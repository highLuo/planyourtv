package com.jay.kidguard.core;

import org.junit.Test;
import static org.junit.Assert.*;

import java.util.*;

/** 题库引擎单测：判题不变式、孩子视图防泄题、关卡筛选、错题本。 */
public class QuestionBankEngineTest {

    private static QuestionBankEngine.Question singleQ() {
        return QuestionBankEngine.Question.single("q1", "勾股定理", "3-4-?",
                Arrays.asList("5", "6", "7", "8"), 0, "解析A", "math", 8);
    }

    private static QuestionBankEngine.Question multiQ() {
        return QuestionBankEngine.Question.multi("q2", "代词", "选出正确代词",
                Arrays.asList("I", "you", "he", "they"), Arrays.asList(0, 3), "解析B", "english", 7);
    }

    @Test
    public void singleChoiceCorrectnessUnchanged() {
        QuestionBankEngine.Question q = singleQ();
        assertTrue(q.isCorrect(Collections.singleton(0)));
        assertFalse(q.isCorrect(Collections.singleton(1)));
        assertFalse(q.isCorrect(new HashSet<>(Arrays.asList(0, 1))));  // 单选多选入不算对
        assertFalse(q.isCorrect(Collections.<Integer>emptySet()));
    }

    @Test
    public void multiChoiceOrderIndependent() {
        QuestionBankEngine.Question q = multiQ();
        assertTrue(q.isMultiple());
        assertTrue(q.isCorrect(new HashSet<>(Arrays.asList(3, 0))));   // 顺序无关
        assertFalse(q.isCorrect(Collections.singleton(0)));
        assertFalse(q.isCorrect(new HashSet<>(Arrays.asList(0, 1))));
    }

    @Test
    public void childViewHasNoAnswers() {
        QuestionBankEngine.ChildView v = singleQ().childView();
        assertEquals("q1", v.id);
        assertEquals(4, v.options.size());
        assertFalse(v.multiple);
        // 视图类字段里不存在 answer 字段（反射确认）
        for (java.lang.reflect.Field f : QuestionBankEngine.ChildView.class.getDeclaredFields()) {
            String n = f.getName().toLowerCase();
            assertFalse("child view must not expose answer: " + n, n.contains("answer"));
        }
    }

    @Test
    public void levelPickRespectsFiltersAndSize() {
        List<QuestionBankEngine.Question> bank = new ArrayList<>();
        bank.add(singleQ());
        bank.add(multiQ());
        bank.add(QuestionBankEngine.Question.single("q3", "勾股定理", "5-12-?",
                Arrays.asList("13", "12", "11", "10"), 0, "", "math", 8));
        QuestionBankEngine.Level level = new QuestionBankEngine.Level("L1", "数学8年级",
                "勾股定理", "math", 8, 2);
        List<QuestionBankEngine.Question> picked = QuestionBankEngine.pick(level, bank, 42L);
        assertEquals(2, picked.size());
        for (QuestionBankEngine.Question q : picked) {
            assertEquals("勾股定理", q.point);
            assertEquals("math", q.subject);
            assertEquals(8, q.grade);
        }
    }

    @Test
    public void levelPickDeterministicWithSeed() {
        List<QuestionBankEngine.Question> bank = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            bank.add(QuestionBankEngine.Question.single("q" + i, "P", "stem" + i,
                    Arrays.asList("a", "b", "c", "d"), 0, "", "math", 8));
        }
        QuestionBankEngine.Level level = new QuestionBankEngine.Level("L", "all", null, null, 0, 5);
        List<QuestionBankEngine.Question> a = QuestionBankEngine.pick(level, bank, 7L);
        List<QuestionBankEngine.Question> b = QuestionBankEngine.pick(level, bank, 7L);
        assertEquals(5, a.size());
        for (int i = 0; i < 5; i++) assertEquals(a.get(i).id, b.get(i).id);  // 同 seed 可复现
    }

    @Test
    public void wrongBookRecordAndRemove() {
        QuestionBankEngine.WrongBook book = new QuestionBankEngine.WrongBook();
        book.recordWrong("q1");
        book.recordWrong("q1");
        book.recordWrong("q2");
        assertEquals(2, book.wrongCount("q1"));
        assertEquals(1, book.wrongCount("q2"));
        assertEquals(2, book.size());
        assertTrue(book.recordRight("q1"));
        assertEquals(0, book.wrongCount("q1"));
        assertEquals(1, book.size());
        assertFalse(book.recordRight("q1"));  // 再移除返回 false
    }

    @Test
    public void wrongBookReviewPrefersMostWrong() {
        QuestionBankEngine.WrongBook book = new QuestionBankEngine.WrongBook();
        book.recordWrong("q1");
        book.recordWrong("q1");
        book.recordWrong("q1");
        book.recordWrong("q2");
        List<QuestionBankEngine.Question> bank = new ArrayList<>();
        bank.add(singleQ());
        bank.add(QuestionBankEngine.Question.single("q2", "P", "s2",
                Arrays.asList("a", "b"), 0, "", "math", 8));
        List<QuestionBankEngine.Question> round = book.buildReviewRound(bank, 2, 1L);
        assertEquals(2, round.size());
        assertEquals("q1", round.get(0).id);   // 错3次的排前面
    }

    @Test
    public void validateCatchesBadQuestions() {
        List<QuestionBankEngine.Question> bank = new ArrayList<>();
        bank.add(singleQ());
        bank.add(singleQ());   // 重复 id
        bank.add(QuestionBankEngine.Question.single("bad", "P", "", Arrays.asList("a", "b"), 0, "", "math", 8));
        List<String> errors = QuestionBankEngine.validate(bank);
        assertFalse(errors.isEmpty());
        assertTrue(errors.toString().contains("重复 id"));
        assertTrue(errors.toString().contains("题干为空"));
    }

    @Test
    public void validatePassesGoodBank() {
        List<QuestionBankEngine.Question> bank = Arrays.asList(singleQ(), multiQ());
        assertTrue(QuestionBankEngine.validate(bank).toString(), QuestionBankEngine.validate(bank).isEmpty());
    }
}
