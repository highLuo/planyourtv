package com.jay.kidguard.core;

import org.junit.Test;
import static org.junit.Assert.*;

/** v2.2 自动计时纯函数回归测试。 */
public class UsageClockEngineTest {

    @Test public void tracking_requires_unlock_and_screen_on() {
        assertTrue(UsageClockEngine.tracking(true, true, true));
        assertFalse(UsageClockEngine.tracking(false, true, true));   // 亮屏但未解锁
        assertFalse(UsageClockEngine.tracking(true, false, true));   // 解锁后灭屏
        assertFalse(UsageClockEngine.tracking(true, true, false));   // 自动计时关闭
    }

    @Test public void tick_delta_accumulates_when_active() {
        assertEquals(1000L, UsageClockEngine.tickDelta(true, false, 11000L, 10000L));
    }

    @Test public void tick_delta_zero_when_paused() {
        assertEquals(0L, UsageClockEngine.tickDelta(false, false, 11000L, 10000L));
        assertEquals(0L, UsageClockEngine.tickDelta(true, true, 11000L, 10000L));
    }

    @Test public void tick_delta_rejects_negative_and_jump() {
        assertEquals(0L, UsageClockEngine.tickDelta(true, false, 9000L, 10000L));
        assertEquals(0L, UsageClockEngine.tickDelta(true, false, 15000L, 10000L)); // >3s
        assertEquals(3000L, UsageClockEngine.tickDelta(true, false, 13000L, 10000L));
    }

    @Test public void accumulate_never_goes_backwards() {
        assertEquals(3000L, UsageClockEngine.accumulate(2000L, 1000L));
        assertEquals(2000L, UsageClockEngine.accumulate(2000L, 0L));
        assertEquals(2000L, UsageClockEngine.accumulate(2000L, -500L));
        assertEquals(0L, UsageClockEngine.accumulate(-100L, 0L));
    }

    @Test public void accumulate_no_integer_truncation_regression() {
        long used = 0;
        for (int i = 0; i < 10; i++) used = UsageClockEngine.accumulate(used, 200);
        assertEquals(2000L, used);
        assertEquals(2L, DailyLimitEngine.accumulateSeconds(used));
    }

    @Test public void should_lock_cap_plus_extension() {
        assertFalse(UsageClockEngine.shouldLock(19999L, 20, 0));
        assertTrue(UsageClockEngine.shouldLock(20000L, 20, 0));
        assertFalse(UsageClockEngine.shouldLock(24000L, 20, 5));
        assertTrue(UsageClockEngine.shouldLock(25000L, 20, 5));
    }

    @Test public void should_lock_zero_cap_never_triggers() {
        assertFalse(UsageClockEngine.shouldLock(100000L, 0, 0));
    }

    @Test public void blocking_due_lock_or_armed() {
        assertTrue(UsageClockEngine.blocking(600, 1320, 360, true, true, false));
        assertTrue(UsageClockEngine.blocking(600, 1320, 360, true, false, true));
    }

    @Test public void blocking_curfew_cross_midnight() {
        assertTrue(UsageClockEngine.blocking(1320, 1320, 360, true, false, false)); // 22:00
        assertTrue(UsageClockEngine.blocking(120, 1320, 360, true, false, false));  // 02:00
        assertFalse(UsageClockEngine.blocking(720, 1320, 360, true, false, false)); // 12:00
        assertFalse(UsageClockEngine.blocking(1320, 1320, 360, false, false, false));
    }

    @Test public void locked_time_is_not_backfilled_after_resume() {
        long used = 10000L;
        long last = 1000L;
        used = UsageClockEngine.accumulate(used, UsageClockEngine.tickDelta(true, true, 61000L, last));
        last = 61000L;
        assertEquals(10000L, used); // 锁屏 60 秒不补计
        used = UsageClockEngine.accumulate(used, UsageClockEngine.tickDelta(true, false, 62000L, last));
        assertEquals(11000L, used); // 恢复后只计新的 1 秒
    }

    @Test public void parent_pin_verification() {
        assertTrue(ParentPinEngine.verify("890408"));
        assertTrue(ParentPinEngine.verify(" 890408 "));
        assertFalse(ParentPinEngine.verify("900408"));
        assertFalse(ParentPinEngine.verify(null));
        assertEquals(15L * 60L * 1000L, ParentPinEngine.bypassUntilMs(1000L) - 1000L);
    }
}
