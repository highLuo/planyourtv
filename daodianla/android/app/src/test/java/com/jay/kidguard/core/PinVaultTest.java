package com.jay.kidguard.core;

import org.junit.Test;
import static org.junit.Assert.*;

/** PinVault 单测：哈希、迁移兼容、恢复码、错误锁定。 */
public class PinVaultTest {

    @Test
    public void hashAndVerifyCorrectPin() {
        String salt = PinVault.newSalt();
        String hash = PinVault.hashPin("900408", salt);
        assertNotNull(hash);
        assertEquals(64, hash.length());               // 32 字节 = 64 hex
        assertTrue(PinVault.verify("900408", salt, hash));
        assertTrue(PinVault.verify(" 900408 ", salt, hash));  // trim 兼容
    }

    @Test
    public void wrongPinRejected() {
        String salt = PinVault.newSalt();
        String hash = PinVault.hashPin("890408", salt);
        assertFalse(PinVault.verify("900408", salt, hash));
        assertFalse(PinVault.verify("890409", salt, hash));
        assertFalse(PinVault.verify(null, salt, hash));
    }

    @Test
    public void differentSaltProducesDifferentHash() {
        String h1 = PinVault.hashPin("900408", PinVault.newSalt());
        String h2 = PinVault.hashPin("900408", PinVault.newSalt());
        assertNotEquals(h1, h2);   // 加盐：同 PIN 不同哈希
    }

    @Test
    public void migrationKeepsDefaultPins() {
        // 迁移基线：900408/890408 写入哈希后仍可校验通过（不锁死老用户）
        String[] pins = {"900408", "890408"};
        for (String pin : pins) {
            String salt = PinVault.newSalt();
            String hash = PinVault.hashPin(pin, salt);
            assertTrue("migrated pin " + pin + " must still verify",
                    PinVault.verify(pin, salt, hash));
        }
    }

    @Test
    public void recoveryCodeIs12DigitsAndHashed() {
        String code = PinVault.newRecoveryCode();
        assertEquals(12, code.length());
        assertTrue(code.matches("\\d{12}"));
        String hash = PinVault.hashRecovery(code);
        assertNotNull(hash);
        assertTrue(PinVault.verifyRecovery(code, hash));
        assertFalse(PinVault.verifyRecovery("000000000000".equals(code) ? "111111111111" : "000000000000", hash));
    }

    @Test
    public void recoveryHashDoesNotContainPlainCode() {
        String code = PinVault.newRecoveryCode();
        String hash = PinVault.hashRecovery(code);
        assertFalse(hash.contains(code));   // 落盘哈希不含明文
    }

    @Test
    public void constantTimeEqualsWorks() {
        assertTrue(PinVault.constantTimeEquals("abc", "abc"));
        assertFalse(PinVault.constantTimeEquals("abc", "abd"));
        assertFalse(PinVault.constantTimeEquals("abc", "abcd"));
        assertFalse(PinVault.constantTimeEquals(null, "abc"));
    }

    @Test
    public void fiveFailuresLockTenMinutes() {
        long now = 1_000_000L;
        PinVault.LockState s = PinVault.LockState.fresh();
        for (int i = 0; i < 4; i++) {
            s = PinVault.recordFailure(s, now);
            assertFalse(PinVault.isLocked(s, now));     // 前 4 次不锁
        }
        s = PinVault.recordFailure(s, now);             // 第 5 次锁定
        assertTrue(PinVault.isLocked(s, now));
        assertEquals(now + PinVault.LOCKOUT_MS, s.lockUntilMs);
        assertTrue(PinVault.isLocked(s, now + PinVault.LOCKOUT_MS - 1));
        assertFalse(PinVault.isLocked(s, now + PinVault.LOCKOUT_MS)); // 到期解锁
    }

    @Test
    public void failedAttemptsDuringLockDoNotExtend() {
        long now = 1_000_000L;
        PinVault.LockState s = PinVault.LockState.fresh();
        for (int i = 0; i < PinVault.MAX_FAILED; i++) s = PinVault.recordFailure(s, now);
        long lockedUntil = s.lockUntilMs;
        PinVault.LockState s2 = PinVault.recordFailure(s, now + 1000L);
        assertEquals(lockedUntil, s2.lockUntilMs);      // 锁定期内失败不延长
        assertEquals(PinVault.MAX_FAILED, s2.failedCount);
    }

    @Test
    public void successResetsFailedCount() {
        PinVault.LockState s = PinVault.LockState.fresh();
        s = PinVault.recordFailure(s, 100L);
        s = PinVault.recordFailure(s, 200L);
        assertEquals(2, s.failedCount);
        s = PinVault.recordSuccess();
        assertEquals(0, s.failedCount);
        assertEquals(0L, s.lockUntilMs);
        assertFalse(PinVault.isLocked(s, 300L));
    }
}
