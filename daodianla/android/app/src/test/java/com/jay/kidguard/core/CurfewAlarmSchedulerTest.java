package com.jay.kidguard.core;

import org.junit.Test;

import java.util.Calendar;

import static org.junit.Assert.*;

/** CurfewAlarmScheduler 纯逻辑单测（闹钟下次触发时刻）。 */
public class CurfewAlarmSchedulerTest {

    private static long at(int hour, int minute) {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, hour);
        c.set(Calendar.MINUTE, minute);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static int minuteOf(long ms) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ms);
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
    }

    @Test
    public void beforeStart_triggersTodayAtStart() {
        // 现在 21:00，start=22:00 → 今天 22:00
        long now = at(21, 0);
        long next = CurfewAlarmScheduler.nextTriggerMs(now, 22 * 60);
        assertEquals(22 * 60, minuteOf(next));
        assertTrue(next > now);
    }

    @Test
    public void exactlyAtStart_triggersTomorrow() {
        // 现在正好 22:00（这次已到），下次应是明天 22:00
        long now = at(22, 0);
        long next = CurfewAlarmScheduler.nextTriggerMs(now, 22 * 60);
        assertEquals(22 * 60, minuteOf(next));
        assertTrue("必须严格大于 now，避免反复立即触发", next > now);
        assertEquals(CurfewAlarmScheduler.DAY_MS, next - now);
    }

    @Test
    public void afterStart_triggersTomorrow() {
        // 现在 23:30，start=22:00 → 明天 22:00
        long now = at(23, 30);
        long next = CurfewAlarmScheduler.nextTriggerMs(now, 22 * 60);
        assertEquals(22 * 60, minuteOf(next));
        assertTrue(next > now);
    }

    @Test
    public void earlyMorning_triggersTodayEvening() {
        // 现在 03:00，start=22:00 → 今天 22:00（不是昨天，也不是明天）
        long now = at(3, 0);
        long next = CurfewAlarmScheduler.nextTriggerMs(now, 22 * 60);
        assertEquals(22 * 60, minuteOf(next));
        assertTrue(next > now);
        assertTrue("应是当天晚上，间隔 < 24h", next - now < CurfewAlarmScheduler.DAY_MS);
    }

    @Test
    public void nonRoundStartMinute() {
        // start=22:30
        long now = at(20, 0);
        long next = CurfewAlarmScheduler.nextTriggerMs(now, 22 * 60 + 30);
        assertEquals(22 * 60 + 30, minuteOf(next));
    }

    @Test
    public void delayNeverNegative() {
        long now = at(23, 59);
        long delay = CurfewAlarmScheduler.delayFromNow(now, 22 * 60);
        assertTrue(delay > 0);
        assertTrue(delay <= CurfewAlarmScheduler.DAY_MS);
    }

    @Test
    public void normalizeOutOfRangeStart() {
        // startMin 越界时归一化（防御性）：1440+30 → 30 分
        long now = at(0, 1);
        long next = CurfewAlarmScheduler.nextTriggerMs(now, 1440 + 30);
        assertEquals(30, minuteOf(next));
    }
}
