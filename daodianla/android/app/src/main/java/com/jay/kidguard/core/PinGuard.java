package com.jay.kidguard.core;

import android.content.Context;

/**
 * PIN 统一门面（v2.3）：迁移 + 校验 + 错误锁定 + 恢复码重置。
 *
 * 迁移策略（保证 900408/890408 不失效）：
 *   - 首次启动时若 KEY_PIN_MIGRATED=false，把默认明文 PIN 哈希化落盘；
 *   - 校验时：已迁移走哈希比对；未迁移（异常回退）走旧明文常量比对，绝不把老用户锁在门外。
 *   - 恢复码只显示一次：生成时返回明文，落盘只存哈希；重置 PIN 时用恢复码校验。
 */
public final class PinGuard {

    public enum Kind { APP, PARENT }

    private PinGuard() {}

    /** 首次启动迁移：把默认 PIN 900408/890408 与恢复码哈希化落盘。返回是否本次完成迁移。 */
    public static boolean migrateIfNeeded(Context c) {
        if (GuardStore.isPinMigrated(c)) return false;
        String salt = PinVault.newSalt();
        String appHash = PinVault.hashPin(AppLockEngine.APP_OPEN_PIN, salt);
        String parentHash = PinVault.hashPin(ParentPinEngine.PARENT_PIN, salt);
        String code = PinVault.newRecoveryCode();
        String recoveryHash = PinVault.hashRecovery(code);
        GuardStore.savePinVault(c, salt, appHash, parentHash, recoveryHash);
        // 恢复码明文在此处交给调用方显示一次；本门面不落盘明文。
        LastRecoveryCode.set(code);
        return true;
    }

    /** 进程内暂存本次生成的恢复码明文（只内存，不落盘），供首次启动展示一次。 */
    public static final class LastRecoveryCode {
        private static String code;
        public static void set(String v) { code = v; }
        public static String get() { return code; }
        public static void clear() { code = null; }
    }

    /** 是否已锁定（锁定期内任何 PIN 都不接受）。 */
    public static boolean isLocked(Context c) {
        return PinVault.isLocked(GuardStore.getLockState(c), System.currentTimeMillis());
    }

    /** 锁定剩余秒数（供 UI 提示）。 */
    public static long remainingLockSeconds(Context c) {
        long until = GuardStore.getLockUntilMs(c);
        return Math.max(0, (until - System.currentTimeMillis()) / 1000L);
    }

    /** 校验 PIN。成功清零失败计数；失败累加，达 5 次锁 10 分钟。 */
    public static boolean verify(Context c, Kind kind, String input) {
        if (isLocked(c)) return false;
        boolean ok;
        if (GuardStore.isPinMigrated(c)) {
            String salt = GuardStore.getPinSalt(c);
            String hash = kind == Kind.APP ? GuardStore.getAppPinHash(c) : GuardStore.getParentPinHash(c);
            ok = PinVault.verify(input, salt, hash);
        } else {
            // 异常回退：未迁移时仍用旧明文，保证不锁死
            ok = kind == Kind.APP ? AppLockEngine.verify(input) : ParentPinEngine.verify(input);
        }
        if (ok) {
            GuardStore.setLockState(c, PinVault.recordSuccess());
        } else {
            GuardStore.setLockState(c,
                    PinVault.recordFailure(GuardStore.getLockState(c), System.currentTimeMillis()));
        }
        return ok;
    }

    /** 用恢复码重置指定 PIN：先校验恢复码，再写入新哈希。成功返回 true。 */
    public static boolean resetPinWithRecovery(Context c, Kind kind, String recoveryCode, String newPin) {
        if (recoveryCode == null || newPin == null || !newPin.matches("\\d{6}")) return false;
        if (!PinVault.verifyRecovery(recoveryCode, GuardStore.getRecoveryHash(c))) return false;
        String salt = GuardStore.getPinSalt(c);
        if (salt == null || salt.isEmpty()) salt = PinVault.newSalt();
        String newHash = PinVault.hashPin(newPin, salt);
        String appHash = kind == Kind.APP ? newHash : GuardStore.getAppPinHash(c);
        String parentHash = kind == Kind.PARENT ? newHash : GuardStore.getParentPinHash(c);
        // 重置 PIN 后作废旧恢复码，生成新恢复码（只存哈希，明文内存返回一次）
        String newCode = PinVault.newRecoveryCode();
        GuardStore.savePinVault(c, salt, appHash, parentHash, PinVault.hashRecovery(newCode));
        LastRecoveryCode.set(newCode);
        GuardStore.setLockState(c, PinVault.recordSuccess());
        return true;
    }
}
