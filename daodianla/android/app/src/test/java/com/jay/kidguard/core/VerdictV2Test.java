package com.jay.kidguard.core;

import org.junit.Test;
import static org.junit.Assert.*;

/** VerdictEngine v2 分支单测：答对延长 / 满额 / 答错停止。 */
public class VerdictV2Test {

    @Test public void correctBeforeCapGrantsExtension() {
        VerdictEngine.Verdict v = VerdictEngine.judgeV2("q1", true, 2, "判别式", 0);
        assertEquals(VerdictEngine.Action.RESUME_WITH_EXTENSION, v.action);
        assertTrue(v.extendGranted);
        assertEquals(300L, v.extendSeconds);
        assertEquals(2, v.wrongCount);  // 错误计数保留
    }

    @Test public void correctAtThirdExtendsToFourth() {
        VerdictEngine.Verdict v = VerdictEngine.judgeV2("q2", true, 0, "勾股", 3);
        assertEquals(VerdictEngine.Action.RESUME_WITH_EXTENSION, v.action);
        assertTrue(v.extendGranted);
    }

    @Test public void correctAtCapIsCapReached() {
        VerdictEngine.Verdict v = VerdictEngine.judgeV2("q3", true, 0, "欧姆", 4);
        assertEquals(VerdictEngine.Action.CAP_REACHED, v.action);
        assertFalse(v.extendGranted);
        assertEquals(0L, v.extendSeconds);
    }

    @Test public void correctBeyondCapIsCapReached() {
        VerdictEngine.Verdict v = VerdictEngine.judgeV2("q4", true, 0, "病句", 5);
        assertEquals(VerdictEngine.Action.CAP_REACHED, v.action);
    }

    @Test public void wrongStopsUsage() {
        VerdictEngine.Verdict v = VerdictEngine.judgeV2("q5", false, 0, "现在完成时", 0);
        assertEquals(VerdictEngine.Action.STOP_USAGE, v.action);
        assertFalse(v.extendGranted);
        assertEquals(1, v.wrongCount);
    }

    @Test public void wrongAfterCorrectStillStops() {
        VerdictEngine.Verdict v = VerdictEngine.judgeV2("q6", false, 3, "判别式", 2);
        assertEquals(VerdictEngine.Action.STOP_USAGE, v.action);
        assertEquals(4, v.wrongCount);
    }

    @Test public void v1CompatJudgeStillWorks() {
        VerdictEngine.Verdict ok = VerdictEngine.judge("q7", true, 1, 10, 10, "勾股");
        assertEquals(VerdictEngine.Action.RESUME_COUNTDOWN, ok.action);
        VerdictEngine.Verdict wrong = VerdictEngine.judge("q8", false, 0, 10, 10, "勾股");
        assertEquals(VerdictEngine.Action.NEXT_SAME_POINT, wrong.action);
        VerdictEngine.Verdict cool = VerdictEngine.judge("q9", false, 10, 10, 10, "勾股");
        assertEquals(VerdictEngine.Action.COOLDOWN_10MIN, cool.action);
    }

    @Test public void guardStateLockInvariant() {
        assertTrue(GuardState.QUIZ_LOCKED.isLocked());
        assertTrue(GuardState.USAGE_STOPPED.isLocked());
        assertTrue(GuardState.PARENT_UNLOCK_REQUIRED.isLocked());
        assertFalse(GuardState.IDLE.isLocked());
        assertFalse(GuardState.COUNTDOWN.isLocked());
        assertFalse(GuardState.SESSION_END.isLocked());
    }
}
