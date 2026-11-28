package com.jay.kidguard.core;

import org.junit.Test;
import java.util.Arrays;
import static org.junit.Assert.*;

/** 核心逻辑单测：设计文档 §7 验收口径中可纯函数验证的部分。 */
public class CoreLogicTest {

    // ---- 判题三条核心用例（答对放行 / 答错继续 / 错11次冷却）----

    @Test
    public void correct_resumesImmediately_keepsWrongCount() {
        VerdictEngine.Verdict v = VerdictEngine.judge("q1", true, 4, 10, 10, "判别式");
        assertTrue(v.correct);
        assertEquals(4, v.wrongCount);              // 错误计数保留
        assertEquals(VerdictEngine.Action.RESUME_COUNTDOWN, v.action);
        assertEquals(0, v.cooldownMin);
    }

    @Test
    public void wrong_continuesWithNextQuestion_noEndSession() {
        VerdictEngine.Verdict v = VerdictEngine.judge("q1", false, 0, 10, 10, "判别式");
        assertFalse(v.correct);
        assertEquals(1, v.wrongCount);
        assertEquals(VerdictEngine.Action.NEXT_SAME_POINT, v.action);
        assertEquals(0, v.cooldownMin);             // 无强制等待
    }

    @Test
    public void wrongTenth_stillContinues() {
        VerdictEngine.Verdict v = VerdictEngine.judge("q1", false, 9, 10, 10, "判别式");
        assertEquals(10, v.wrongCount);
        assertEquals(VerdictEngine.Action.NEXT_SAME_POINT, v.action);
    }

    @Test
    public void wrongEleventh_triggersCooldown10Min() {
        VerdictEngine.Verdict v = VerdictEngine.judge("q1", false, 10, 10, 10, "判别式");
        assertEquals(11, v.wrongCount);
        assertEquals(VerdictEngine.Action.COOLDOWN_10MIN, v.action);
        assertEquals(10, v.cooldownMin);
    }

    @Test
    public void cooldownResetsWrongCount() {
        assertEquals(0, VerdictEngine.resetAfterCooldown());
    }

    // ---- 日上限 ----

    @Test
    public void weekdayCap60() {
        assertEquals(60, DailyLimitEngine.capMinutes(false, 60, 240, false, 0));
    }

    @Test
    public void holidayCap240() {
        assertEquals(240, DailyLimitEngine.capMinutes(true, 60, 240, false, 0));
    }

    @Test
    public void customCapOverrides() {
        assertEquals(45, DailyLimitEngine.capMinutes(false, 60, 240, true, 45));
    }

    @Test
    public void dailyLimitReachedLocks() {
        DailyLimitEngine.Status s = DailyLimitEngine.evaluate(
                60L * 60, false, 60, 240, false, 0, 0, "weekday");
        assertTrue(s.overLimit);
    }

    @Test
    public void pinExtension15minUnlocks() {
        DailyLimitEngine.Status s = DailyLimitEngine.evaluate(
                60L * 60, false, 60, 240, false, 0, 15L * 60, "weekday");
        assertFalse(s.overLimit);                   // 追加15分钟后未超限
    }

    @Test
    public void newDayClears() {
        assertTrue(DailyLimitEngine.isNewDay("2026-11-19", "2026-11-18"));
        assertFalse(DailyLimitEngine.isNewDay("2026-11-19", "2026-11-19"));
    }

    @Test
    public void accumulateSecondsDoesNotLoseSmallTicks() {
        // 回归测试：每 tick 200ms 若直接 delta/1000 会恒0；集中转换后应正确累加
        long ms = 0;
        for (int i = 0; i < 5; i++) ms += 200;         // 5 tick × 200ms = 1000ms
        assertEquals(1L, DailyLimitEngine.accumulateSeconds(ms));
        assertEquals(0L, DailyLimitEngine.accumulateSeconds(999));
        assertEquals(60L, DailyLimitEngine.accumulateSeconds(60_000));
    }

    // ---- 题库校验 ----

    private QuestionValidator.Question q(String kp, String type, String[] opts, int ans, int line) {
        return new QuestionValidator.Question("id", kp, type, Arrays.asList(opts), ans, line);
    }

    @Test
    public void validQuestionPasses() {
        QuestionValidator.ValidationResult r = QuestionValidator.validate(
                q("判别式", "choice", new String[]{"A", "B", "C", "D"}, 1, 5));
        assertTrue(r.reason, r.ok);
    }

    @Test
    public void answerIndexOutOfRangeFailsWithLineNo() {
        QuestionValidator.ValidationResult r = QuestionValidator.validate(
                q("判别式", "choice", new String[]{"A", "B"}, 5, 12));
        assertFalse(r.ok);
        assertEquals(12, r.lineNo);
    }

    @Test
    public void emptyKnowledgePointFails() {
        QuestionValidator.ValidationResult r = QuestionValidator.validate(
                q("", "choice", new String[]{"A", "B"}, 0, 3));
        assertFalse(r.ok);
        assertEquals(3, r.lineNo);
    }

    @Test
    public void duplicateOptionsFail() {
        QuestionValidator.ValidationResult r = QuestionValidator.validate(
                q("判别式", "choice", new String[]{"A", "A"}, 0, 7));
        assertFalse(r.ok);
        assertEquals(7, r.lineNo);
    }

    @Test
    public void childViewHasNoAnswerField() {
        QuestionValidator.Question question = q("判别式", "choice", new String[]{"A", "B"}, 1, 1);
        QuestionValidator.QuestionView view = QuestionValidator.toChildView(question, "题干");
        // 视图类不含 answerIndex 字段（编译期保证）
        boolean hasAnswerField = false;
        for (java.lang.reflect.Field f : QuestionValidator.QuestionView.class.getDeclaredFields()) {
            if (f.getName().toLowerCase().contains("answer")) hasAnswerField = true;
        }
        assertFalse("下发视图不得含答案字段", hasAnswerField);
    }

    // ---- 状态枚举 ----

    @Test
    public void lockedStates() {
        assertTrue(GuardState.QUIZ_LOCKED.isLocked());
        assertTrue(GuardState.COOLDOWN_10MIN.isLocked());
        assertTrue(GuardState.DAILY_LIMIT_REACHED.isLocked());
        assertTrue(GuardState.CURFEW_LOCKED.isLocked());
        assertFalse(GuardState.COUNTDOWN.isLocked());
    }
}
