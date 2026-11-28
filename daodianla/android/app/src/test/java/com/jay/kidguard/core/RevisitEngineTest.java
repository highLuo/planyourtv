package com.jay.kidguard.core;

import org.junit.Test;
import static org.junit.Assert.*;

/** 超时复访强化考核引擎单测：覆盖超时/复访边界、组合判定、弹题间隔。 */
public class RevisitEngineTest {

    @Test
    public void overtimeBoundary() {
        assertFalse("59分59秒未超时", RevisitEngine.overtimeReached(59 * 60L + 59));
        assertTrue("恰好60分钟触发超时", RevisitEngine.overtimeReached(60 * 60L));
        assertTrue("超过60分钟触发超时", RevisitEngine.overtimeReached(61 * 60L));
    }

    @Test
    public void revisitBoundary() {
        long min29 = 29 * 60L * 1000L;
        long min30 = 30 * 60L * 1000L;
        assertFalse("停用29分钟未达复访", RevisitEngine.revisitReached(min29));
        assertTrue("恰好30分钟触发复访", RevisitEngine.revisitReached(min30));
        assertTrue("超过30分钟触发复访", RevisitEngine.revisitReached(min30 + 1000));
    }

    @Test
    public void shouldReinforceAnyCondition() {
        long shortGap = 5 * 60L * 1000L;
        long longGap = 40 * 60L * 1000L;
        assertFalse("未超时且未复访", RevisitEngine.shouldReinforce(30 * 60L, shortGap));
        assertTrue("仅超时", RevisitEngine.shouldReinforce(60 * 60L, shortGap));
        assertTrue("仅复访", RevisitEngine.shouldReinforce(10 * 60L, longGap));
        assertTrue("超时且复访", RevisitEngine.shouldReinforce(70 * 60L, longGap));
    }

    @Test
    public void quizIntervalSelection() {
        long normalReal = 5L * 60 * 1000;
        assertEquals("常规用真实间隔", normalReal, RevisitEngine.quizIntervalMs(false, normalReal, false));
        assertEquals("强化真实=5分钟", 5 * 60L * 1000L, RevisitEngine.quizIntervalMs(true, normalReal, false));
        assertEquals("强化演示=5秒", 5_000L, RevisitEngine.quizIntervalMs(true, 5_000L, true));
        assertEquals("常规演示=5秒", 5_000L, RevisitEngine.quizIntervalMs(false, 5_000L, true));
    }

    @Test
    public void constantsCorrect() {
        assertEquals(60L, RevisitEngine.OVERTIME_MIN);
        assertEquals(30L, RevisitEngine.REVISIT_GAP_MIN);
        assertEquals(5L, RevisitEngine.REINFORCED_QUIZ_INTERVAL_MIN);
    }
}
