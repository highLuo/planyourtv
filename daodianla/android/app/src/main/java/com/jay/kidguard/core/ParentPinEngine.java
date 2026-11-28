package com.jay.kidguard.core;

/**
 * 家长 PIN 统一闸门（v2.2，纯函数）。
 * 所有设置修改、宵禁临时解除、答错/超限后的追加时长都必须经过本校验。
 * App 打开密码（900408）由 AppLockEngine 独立负责，两者不混用。
 */
public final class ParentPinEngine {

    public static final String PARENT_PIN = "890408";
    /** 家长 PIN 临时解除宵禁的有效期：15 分钟。 */
    public static final long CURFEW_BYPASS_MS = 15L * 60L * 1000L;

    private ParentPinEngine() {}

    public static boolean verify(String input) {
        return input != null && PARENT_PIN.equals(input.trim());
    }

    public static boolean isSixDigits(String input) {
        return input != null && input.matches("\\d{6}");
    }

    public static long bypassUntilMs(long nowWallMs) {
        return nowWallMs + CURFEW_BYPASS_MS;
    }
}
