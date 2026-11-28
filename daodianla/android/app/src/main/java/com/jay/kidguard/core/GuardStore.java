package com.jay.kidguard.core;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 持久化存储（v2.0 进程重启恢复的核心）。
 * 把当日累计时长、延长次数、到期锁屏标记、会话参数落盘，进程被杀/重启后可读回恢复锁屏。
 *
 * 计时归属：
 *   - v2.1 及以前：Activity/Service 依 foreground 互斥累计；
 *   - v2.2 起：唯一计时源是 GuardForegroundService，解锁+亮屏自动累计、灭屏暂停；
 *     MainActivity 只读当日累计用于展示，彻底消除双重计时与"必须打开 App"前提。
 */
public final class GuardStore {
    public static final String PREF = "kidguard_prefs";

    public static final String KEY_DAY_KEY = "day_key";
    public static final String KEY_DAILY_USED_MS = "daily_used_ms";
    public static final String KEY_EXT_COUNT = "extension_count";
    public static final String KEY_EXT_SEC = "extension_sec";
    public static final String KEY_DUE_LOCK = "due_lock_pending";
    public static final String KEY_LAST_END_MS = "last_session_end_ms";
    public static final String KEY_SESSION_ACTIVE = "session_active";
    public static final String KEY_FOREGROUND = "foreground";

    // v2.2 自动计时：解锁+亮屏状态、自动计时总开关、家长 PIN 宵禁临时解除截止时刻（wall ms）
    public static final String KEY_TRACKING = "tracking";
    public static final String KEY_AUTO_TRACK_ENABLED = "auto_track_enabled";
    public static final String KEY_CURFEW_BYPASS_MS = "curfew_bypass_until_ms";

    // 会话参数（Activity 启动时按演示/真实模式写入，Service 读取判定）
    public static final String KEY_CAP_SEC = "cap_sec";                       // 当前到点上限秒
    public static final String KEY_EXTEND_PER_CORRECT_SEC = "extend_per_sec"; // 答对一次延长秒
    public static final String KEY_UNLOCK_GRANT_SEC = "unlock_grant_sec";     // 家长解锁追加秒

    // 宵禁长期配置 + 当日触发标记（v2.1：进程被杀后依然生效的核心持久化）
    public static final String KEY_CURFEW_ENABLED = "curfew_enabled";         // 宵禁开关（长期）
    public static final String KEY_CURFEW_START_MIN = "curfew_start_min";     // 开始分钟（长期）
    public static final String KEY_CURFEW_END_MIN = "curfew_end_min";         // 结束分钟（长期）
    public static final String KEY_CURFEW_ARMED = "curfew_armed";             // 当日到点已触发（跨日清零）

    // v2.3 PIN 金库：只存 salt+hash，不存明文；恢复码只存 hash
    public static final String KEY_PIN_SALT = "pin_salt";                     // 统一 salt（hex）
    public static final String KEY_APP_PIN_HASH = "app_pin_hash";             // App 打开密码哈希
    public static final String KEY_PARENT_PIN_HASH = "parent_pin_hash";       // 家长 PIN 哈希
    public static final String KEY_RECOVERY_HASH = "recovery_hash";           // 恢复码哈希
    public static final String KEY_PIN_MIGRATED = "pin_migrated";             // 明文→哈希迁移完成标记
    public static final String KEY_FAILED_COUNT = "pin_failed_count";         // 连续失败次数
    public static final String KEY_LOCK_UNTIL_MS = "pin_lock_until_ms";       // 锁定截止 wall ms

    // v2.3 局域网家长端：随机 token + 授权开关
    public static final String KEY_WEB_ENABLED = "web_enabled";               // 局域网家长端开关（默认关）
    public static final String KEY_WEB_TOKEN = "web_token";                   // 随机访问 token

    private GuardStore() {}

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static String getDayKey(Context c) { return sp(c).getString(KEY_DAY_KEY, ""); }
    public static void setDayKey(Context c, String v) { sp(c).edit().putString(KEY_DAY_KEY, v).apply(); }

    public static long getDailyUsedMs(Context c) { return sp(c).getLong(KEY_DAILY_USED_MS, 0L); }
    public static void setDailyUsedMs(Context c, long v) { sp(c).edit().putLong(KEY_DAILY_USED_MS, v).apply(); }

    public static int getExtCount(Context c) { return sp(c).getInt(KEY_EXT_COUNT, 0); }
    public static void setExtCount(Context c, int v) { sp(c).edit().putInt(KEY_EXT_COUNT, v).apply(); }

    public static long getExtSec(Context c) { return sp(c).getLong(KEY_EXT_SEC, 0L); }
    public static void setExtSec(Context c, long v) { sp(c).edit().putLong(KEY_EXT_SEC, v).apply(); }

    public static boolean getDueLock(Context c) { return sp(c).getBoolean(KEY_DUE_LOCK, false); }
    public static void setDueLock(Context c, boolean v) { sp(c).edit().putBoolean(KEY_DUE_LOCK, v).apply(); }

    public static long getLastEndMs(Context c) { return sp(c).getLong(KEY_LAST_END_MS, 0L); }
    public static void setLastEndMs(Context c, long v) { sp(c).edit().putLong(KEY_LAST_END_MS, v).apply(); }

    public static boolean getSessionActive(Context c) { return sp(c).getBoolean(KEY_SESSION_ACTIVE, false); }
    public static void setSessionActive(Context c, boolean v) { sp(c).edit().putBoolean(KEY_SESSION_ACTIVE, v).apply(); }

    public static boolean getForeground(Context c) { return sp(c).getBoolean(KEY_FOREGROUND, false); }
    public static void setForeground(Context c, boolean v) { sp(c).edit().putBoolean(KEY_FOREGROUND, v).apply(); }

    public static long getCapSec(Context c) { return sp(c).getLong(KEY_CAP_SEC, 3600L); }
    public static void setCapSec(Context c, long v) { sp(c).edit().putLong(KEY_CAP_SEC, v).apply(); }

    public static long getExtendPerSec(Context c) { return sp(c).getLong(KEY_EXTEND_PER_CORRECT_SEC, 300L); }
    public static void setExtendPerSec(Context c, long v) { sp(c).edit().putLong(KEY_EXTEND_PER_CORRECT_SEC, v).apply(); }

    public static long getUnlockGrantSec(Context c) { return sp(c).getLong(KEY_UNLOCK_GRANT_SEC, 900L); }
    public static void setUnlockGrantSec(Context c, long v) { sp(c).edit().putLong(KEY_UNLOCK_GRANT_SEC, v).apply(); }

    // ---- 宵禁配置（长期保存，进程被杀/重启都保留）----
    public static boolean getCurfewEnabled(Context c) { return sp(c).getBoolean(KEY_CURFEW_ENABLED, true); }
    public static void setCurfewEnabled(Context c, boolean v) { sp(c).edit().putBoolean(KEY_CURFEW_ENABLED, v).apply(); }

    public static int getCurfewStartMin(Context c) {
        return sp(c).getInt(KEY_CURFEW_START_MIN, CurfewEngine.DEFAULT_START_MIN);
    }
    public static void setCurfewStartMin(Context c, int v) { sp(c).edit().putInt(KEY_CURFEW_START_MIN, v).apply(); }

    public static int getCurfewEndMin(Context c) {
        return sp(c).getInt(KEY_CURFEW_END_MIN, CurfewEngine.DEFAULT_END_MIN);
    }
    public static void setCurfewEndMin(Context c, int v) { sp(c).edit().putInt(KEY_CURFEW_END_MIN, v).apply(); }

    public static boolean getCurfewArmed(Context c) { return sp(c).getBoolean(KEY_CURFEW_ARMED, false); }
    public static void setCurfewArmed(Context c, boolean v) { sp(c).edit().putBoolean(KEY_CURFEW_ARMED, v).apply(); }

    // ---- v2.2 自动计时状态（长期开关 + 当日运行状态）----
    public static boolean getTracking(Context c) { return sp(c).getBoolean(KEY_TRACKING, false); }
    public static void setTracking(Context c, boolean v) { sp(c).edit().putBoolean(KEY_TRACKING, v).apply(); }

    public static boolean getAutoTrackEnabled(Context c) { return sp(c).getBoolean(KEY_AUTO_TRACK_ENABLED, true); }
    public static void setAutoTrackEnabled(Context c, boolean v) { sp(c).edit().putBoolean(KEY_AUTO_TRACK_ENABLED, v).apply(); }

    public static long getCurfewBypassUntilMs(Context c) { return sp(c).getLong(KEY_CURFEW_BYPASS_MS, 0L); }
    public static void setCurfewBypassUntilMs(Context c, long v) { sp(c).edit().putLong(KEY_CURFEW_BYPASS_MS, v).apply(); }
    public static boolean isCurfewBypassActive(Context c) {
        long until = getCurfewBypassUntilMs(c);
        return until > 0L && System.currentTimeMillis() < until;
    }

    /** 跨日清零：日期变化时清空当日累计与延长额度。返回是否发生了清零。
     *  注意：宵禁开关/时段是长期配置，不清；只清当日触发标记 curfew_armed。 */
    public static boolean ensureToday(Context c, String today) {
        if (today.equals(getDayKey(c))) return false;
        sp(c).edit()
                .putString(KEY_DAY_KEY, today)
                .putLong(KEY_DAILY_USED_MS, 0L)
                .putInt(KEY_EXT_COUNT, 0)
                .putLong(KEY_EXT_SEC, 0L)
                .putBoolean(KEY_DUE_LOCK, false)
                .putBoolean(KEY_SESSION_ACTIVE, false)
                .putBoolean(KEY_CURFEW_ARMED, false)
                .putBoolean(KEY_TRACKING, false)
                .putLong(KEY_CURFEW_BYPASS_MS, 0L)
                .apply();
        return true;
    }

    // ---- v2.3 PIN 金库 ----
    public static String getPinSalt(Context c) { return sp(c).getString(KEY_PIN_SALT, ""); }
    public static String getAppPinHash(Context c) { return sp(c).getString(KEY_APP_PIN_HASH, ""); }
    public static String getParentPinHash(Context c) { return sp(c).getString(KEY_PARENT_PIN_HASH, ""); }
    public static String getRecoveryHash(Context c) { return sp(c).getString(KEY_RECOVERY_HASH, ""); }
    public static boolean isPinMigrated(Context c) { return sp(c).getBoolean(KEY_PIN_MIGRATED, false); }

    /** 一次性写入 PIN 三件套（迁移/改 PIN 用），关键态用 commit 保证落盘。 */
    public static void savePinVault(Context c, String salt, String appHash, String parentHash, String recoveryHash) {
        sp(c).edit()
                .putString(KEY_PIN_SALT, salt)
                .putString(KEY_APP_PIN_HASH, appHash)
                .putString(KEY_PARENT_PIN_HASH, parentHash)
                .putString(KEY_RECOVERY_HASH, recoveryHash)
                .putBoolean(KEY_PIN_MIGRATED, true)
                .commit();   // 关键态：必须落盘，防止重启后 PIN 校验回退到明文
    }

    public static int getFailedCount(Context c) { return sp(c).getInt(KEY_FAILED_COUNT, 0); }
    public static long getLockUntilMs(Context c) { return sp(c).getLong(KEY_LOCK_UNTIL_MS, 0L); }
    public static PinVault.LockState getLockState(Context c) {
        return new PinVault.LockState(getFailedCount(c), getLockUntilMs(c));
    }
    public static void setLockState(Context c, PinVault.LockState s) {
        sp(c).edit().putInt(KEY_FAILED_COUNT, s.failedCount).putLong(KEY_LOCK_UNTIL_MS, s.lockUntilMs).commit();
    }

    // ---- v2.3 局域网家长端 ----
    public static boolean isWebEnabled(Context c) { return sp(c).getBoolean(KEY_WEB_ENABLED, false); }
    public static void setWebEnabled(Context c, boolean v) { sp(c).edit().putBoolean(KEY_WEB_ENABLED, v).commit(); }
    public static String getWebToken(Context c) { return sp(c).getString(KEY_WEB_TOKEN, ""); }
    public static void setWebToken(Context c, String v) { sp(c).edit().putString(KEY_WEB_TOKEN, v).commit(); }

    /** 家长恢复出厂：清空所有守护数据。 */
    public static void clearAll(Context c) { sp(c).edit().clear().apply(); }
}
