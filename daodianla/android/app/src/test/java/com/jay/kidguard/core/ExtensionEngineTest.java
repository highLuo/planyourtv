package com.jay.kidguard.core;

import org.junit.Test;
import static org.junit.Assert.*;

/** 答题延长额度引擎单测（v2.0）。 */
public class ExtensionEngineTest {

    @Test public void constantsMatchSpec() {
        assertEquals(5, ExtensionEngine.GRANT_MIN_PER_CORRECT);
        assertEquals(4, ExtensionEngine.MAX_EXTEND_COUNT);
        assertEquals(20, ExtensionEngine.CAP_MIN);
        assertEquals(15, ExtensionEngine.PARENT_UNLOCK_GRANT_MIN);
        assertEquals(300L, ExtensionEngine.grantSeconds());
        assertEquals(900L, ExtensionEngine.parentUnlockGrantSeconds());
    }

    @Test public void canExtendBoundaries() {
        assertTrue(ExtensionEngine.canExtend(0));
        assertTrue(ExtensionEngine.canExtend(3));
        assertFalse(ExtensionEngine.canExtend(4));
        assertFalse(ExtensionEngine.canExtend(5));
    }

    @Test public void capReachedBoundaries() {
        assertFalse(ExtensionEngine.isCapReached(3));
        assertTrue(ExtensionEngine.isCapReached(4));
        assertTrue(ExtensionEngine.isCapReached(5));
    }

    @Test public void applyCorrectAccumulates() {
        ExtensionEngine.Status s0 = ExtensionEngine.applyCorrect(0, 0L);
        assertEquals(1, s0.usedCount);
        assertEquals(300L, s0.extensionSec);
        assertFalse(s0.capReached);
        assertTrue(s0.canExtend);

        ExtensionEngine.Status s1 = ExtensionEngine.applyCorrect(1, s0.extensionSec);
        assertEquals(2, s1.usedCount);
        assertEquals(600L, s1.extensionSec);

        ExtensionEngine.Status s3 = ExtensionEngine.applyCorrect(3, 900L);
        assertEquals(4, s3.usedCount);
        assertEquals(1200L, s3.extensionSec);  // 20 分钟封顶
        assertTrue(s3.capReached);
        assertFalse(s3.canExtend);
    }

    @Test public void applyCorrectAtCapIsNoop() {
        ExtensionEngine.Status capped = ExtensionEngine.applyCorrect(4, 1200L);
        assertEquals(4, capped.usedCount);
        assertEquals(1200L, capped.extensionSec);
        assertTrue(capped.capReached);
    }

    @Test public void parentUnlockGrantsBeyondCap() {
        // 满 20 分钟后家长 PIN 解锁：追加 15 分钟，不限次数
        long afterCap = 1200L;
        long afterUnlock1 = afterCap + ExtensionEngine.parentUnlockGrantSeconds();
        long afterUnlock2 = afterUnlock1 + ExtensionEngine.parentUnlockGrantSeconds();
        assertEquals(2100L, afterUnlock1);  // 35 分钟
        assertEquals(3000L, afterUnlock2);  // 50 分钟
    }

    @Test public void resetForNewDay() {
        ExtensionEngine.Status r = ExtensionEngine.resetForNewDay();
        assertEquals(0, r.usedCount);
        assertEquals(0L, r.extensionSec);
        assertTrue(r.canExtend);
    }

    @Test public void evaluateMatchesCount() {
        assertTrue(ExtensionEngine.evaluate(2, 600L).canExtend);
        assertTrue(ExtensionEngine.evaluate(4, 1200L).capReached);
    }
}
