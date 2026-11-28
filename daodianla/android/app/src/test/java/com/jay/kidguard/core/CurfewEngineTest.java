package com.jay.kidguard.core;

import org.junit.Test;
import static org.junit.Assert.*;

/** 宵禁引擎单测：默认22点、跨午夜、白名单、边界。 */
public class CurfewEngineTest {

    // ---- 时间解析 ----
    @Test
    public void parseTimeBasic() {
        assertEquals(22 * 60, CurfewEngine.parseTime("22:00"));
        assertEquals(6 * 60, CurfewEngine.parseTime("06:00"));
        assertEquals(23 * 60 + 30, CurfewEngine.parseTime("23:30"));
        assertEquals(0, CurfewEngine.parseTime("0:00"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void parseTimeRejectsBadFormat() {
        CurfewEngine.parseTime("25:00");       // 小时越界
    }

    @Test(expected = IllegalArgumentException.class)
    public void parseTimeRejectsBadMinute() {
        CurfewEngine.parseTime("22:60");       // 分钟越界
    }

    @Test
    public void formatTimeRoundTrip() {
        assertEquals("22:00", CurfewEngine.formatTime(22 * 60));
        assertEquals("06:05", CurfewEngine.formatTime(6 * 60 + 5));
    }

    // ---- 核心判定：默认 22:00-06:00 跨午夜 ----
    @Test
    public void defaultStartIsCurfew() {
        assertTrue(CurfewEngine.isCurfew(22 * 60, 22 * 60, 6 * 60));
    }

    @Test
    public void afterMidnightStillCurfew() {
        assertTrue(CurfewEngine.isCurfew(1 * 60, 22 * 60, 6 * 60));   // 凌晨1点
        assertTrue(CurfewEngine.isCurfew(5 * 60 + 59, 22 * 60, 6 * 60));
    }

    @Test
    public void daytimeNotCurfew() {
        assertFalse(CurfewEngine.isCurfew(12 * 60, 22 * 60, 6 * 60));  // 中午
        assertFalse(CurfewEngine.isCurfew(18 * 60, 22 * 60, 6 * 60));  // 傍晚
    }

    @Test
    public void endBoundaryIsFree() {
        assertFalse(CurfewEngine.isCurfew(6 * 60, 22 * 60, 6 * 60));   // 06:00 解除
        assertFalse(CurfewEngine.isCurfew(21 * 60 + 59, 22 * 60, 6 * 60)); // 21:59 尚未宵禁，正常可用
    }

    // ---- 同日时段（不跨午夜）----
    @Test
    public void sameDayWindow() {
        assertTrue(CurfewEngine.isCurfew(1 * 60, 1 * 60, 3 * 60));
        assertFalse(CurfewEngine.isCurfew(4 * 60, 1 * 60, 3 * 60));
    }

    @Test
    public void startEqualsEndMeansDisabled() {
        assertFalse(CurfewEngine.isCurfew(12 * 60, 22 * 60, 22 * 60));
        assertFalse(CurfewEngine.evaluate(12 * 60, 22 * 60, 22 * 60).crossMidnight);
    }

    @Test
    public void crossMidnightFlag() {
        assertTrue(CurfewEngine.evaluate(23 * 60, 22 * 60, 6 * 60).crossMidnight);
        assertFalse(CurfewEngine.evaluate(12 * 60, 1 * 60, 3 * 60).crossMidnight);
    }

    // ---- 白名单：仅通话/短信 ----
    @Test
    public void whitelistAllowsPhoneAndSms() {
        assertTrue(CurfewEngine.allowedDuringCurfew(CurfewEngine.AppKind.PHONE));
        assertTrue(CurfewEngine.allowedDuringCurfew(CurfewEngine.AppKind.SMS));
    }

    @Test
    public void whitelistBlocksOtherApps() {
        assertFalse(CurfewEngine.allowedDuringCurfew(CurfewEngine.AppKind.OTHER));
    }

    // ---- 默认常量 ----
    @Test
    public void defaultConstants() {
        assertEquals("22:00", CurfewEngine.formatTime(CurfewEngine.DEFAULT_START_MIN));
        assertEquals("06:00", CurfewEngine.formatTime(CurfewEngine.DEFAULT_END_MIN));
    }
}
