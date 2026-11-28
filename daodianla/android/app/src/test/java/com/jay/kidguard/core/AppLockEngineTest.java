package com.jay.kidguard.core;

import org.junit.Test;
import static org.junit.Assert.*;

/** App 打开密码单测：默认 900408。 */
public class AppLockEngineTest {

    @Test
    public void correctPinUnlocks() {
        assertTrue(AppLockEngine.verify("900408"));
        assertTrue(AppLockEngine.verify(" 900408 "));   // 允许首尾空格
    }

    @Test
    public void wrongPinRejected() {
        assertFalse(AppLockEngine.verify("123456"));   // 与家长PIN区分
        assertFalse(AppLockEngine.verify("900409"));
        assertFalse(AppLockEngine.verify("90040"));
    }

    @Test
    public void nullAndEmptyRejected() {
        assertFalse(AppLockEngine.verify(null));
        assertFalse(AppLockEngine.verify(""));
    }

    @Test
    public void sixDigitFormatCheck() {
        assertTrue(AppLockEngine.isSixDigits("900408"));
        assertFalse(AppLockEngine.isSixDigits("90040"));
        assertFalse(AppLockEngine.isSixDigits("90a408"));
        assertFalse(AppLockEngine.isSixDigits(null));
    }

    @Test
    public void defaultPinIs900408() {
        assertEquals("900408", AppLockEngine.APP_OPEN_PIN);
    }
}
