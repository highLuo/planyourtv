package com.jay.kidguard.core;

import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * PIN 哈希金库（v2.3，纯函数，无 Android 依赖，可 JVM 单测）。
 *
 * 设计基线：docs/05-到点啦两端优化设计.md §2.2，借鉴 planyourtv
 * policy/.../LocalPin.kt（PBKDF2 + 恢复码）与 web/ParentSensitiveAuth.kt（5 次错误锁定）。
 *
 * 硬约束：
 *   - 默认 PIN 900408（App 打开）/ 890408（家长）迁移后仍可 unlock，不把老用户锁在门外。
 *   - 落盘只存 salt + hash，不存明文；恢复码只显示一次，落盘只存 hash。
 *   - 不使用 java.util.Base64（API 26+ 才有），改用自写 hex 编码兼容 minSdk 24。
 *   - PBKDF2WithHmacSHA1 为 Java/Android API 24 都支持的标准算法（SHA256 变体需 API 26）。
 */
public final class PinVault {

    public static final int PBKDF2_ITERATIONS = 60000;
    public static final int SALT_BYTES = 16;
    public static final int HASH_BYTES = 32;
    public static final int RECOVERY_DIGITS = 12;
    public static final int MAX_FAILED = 5;
    public static final long LOCKOUT_MS = 10L * 60L * 1000L;

    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private PinVault() {}

    /** 失败锁定状态（纯值对象）。 */
    public static final class LockState {
        public final int failedCount;
        public final long lockUntilMs;
        public LockState(int failedCount, long lockUntilMs) {
            this.failedCount = failedCount;
            this.lockUntilMs = lockUntilMs;
        }
        public static LockState fresh() { return new LockState(0, 0L); }
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    private static byte[] unhex(String s) {
        if (s == null || (s.length() & 1) != 0) return null;
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** PBKDF2 派生 32 字节哈希，返回 hex 字符串。salt/密码为空返回 null。 */
    public static String hashPin(String pin, String saltHex) {
        if (pin == null || saltHex == null) return null;
        byte[] salt = unhex(saltHex);
        if (salt == null) return null;
        try {
            PBEKeySpec spec = new PBEKeySpec(pin.trim().toCharArray(), salt,
                    PBKDF2_ITERATIONS, HASH_BYTES * 8);
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
            byte[] hash = f.generateSecret(spec).getEncoded();
            spec.clearPassword();
            return hex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 failed", e);
        }
    }

    /** 生成随机 salt（hex）。 */
    public static String newSalt() {
        byte[] salt = new byte[SALT_BYTES];
        RNG.nextBytes(salt);
        return hex(salt);
    }

    /** 恒定时间比较 hex 字符串，防时序侧信道。 */
    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        if (a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) diff |= a.charAt(i) ^ b.charAt(i);
        return diff == 0;
    }

    /** 校验 PIN：输入与已存 salt/hash 比对。任一为空返回 false。 */
    public static boolean verify(String input, String saltHex, String hashHex) {
        if (input == null || saltHex == null || hashHex == null) return false;
        return constantTimeEquals(hashPin(input, saltHex), hashHex);
    }

    /** 生成 12 位数字恢复码。 */
    public static String newRecoveryCode() {
        StringBuilder sb = new StringBuilder(RECOVERY_DIGITS);
        for (int i = 0; i < RECOVERY_DIGITS; i++) sb.append(RNG.nextInt(10));
        return sb.toString();
    }

    /** 恢复码落盘只存哈希：把恢复码规范化后做 PBKDF2（salt 用恢复码自身派生，避免另存 salt）。 */
    public static String hashRecovery(String code) {
        if (code == null || !code.matches("\\d{" + RECOVERY_DIGITS + "}")) return null;
        String salt = hex(sha256(("recovery-salt:" + code).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return hashPin(code, salt);
    }

    /** 校验恢复码（只比对哈希）。 */
    public static boolean verifyRecovery(String code, String recoveryHashHex) {
        if (code == null || recoveryHashHex == null) return false;
        return constantTimeEquals(hashRecovery(code), recoveryHashHex);
    }

    /** 是否处于锁定期。 */
    public static boolean isLocked(LockState state, long nowWallMs) {
        return state != null && state.lockUntilMs > nowWallMs;
    }

    /** 记录一次失败：达 MAX_FAILED 次则锁定 10 分钟。 */
    public static LockState recordFailure(LockState state, long nowWallMs) {
        if (state == null) state = LockState.fresh();
        if (isLocked(state, nowWallMs)) return state;  // 锁定期内失败不累加
        int next = state.failedCount + 1;
        if (next >= MAX_FAILED) return new LockState(next, nowWallMs + LOCKOUT_MS);
        return new LockState(next, 0L);
    }

    /** 校验成功后清零失败计数。 */
    public static LockState recordSuccess() { return LockState.fresh(); }
}
