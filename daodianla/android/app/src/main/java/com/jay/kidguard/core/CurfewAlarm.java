package com.jay.kidguard.core;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * 系统级宵禁闹钟（本轮核心：进程被杀后依然到点生效）。
 *
 * 用 AlarmManager.setExactAndAllowWhileIdle 注册到系统，闹钟由 system_server 持有，
 * 与 App 进程生死解耦：划卡片/内存回收/第三方清理后，到点仍会唤醒 CurfewAlarmReceiver。
 *
 * 边界（如实）：
 *   - 用户「强行停止 Force Stop」会由系统冻结闹钟，无法触发（Android 硬限制）；
 *   - 开机后需 BootReceiver 重新注册；覆盖安装后需 MY_PACKAGE_REPLACED 重新注册。
 */
public final class CurfewAlarm {

    public static final String ACTION_CURFEW_DUE = "com.jay.kidguard.CURFEW_DUE";
    private static final int REQ_CODE = 9101;
    private static final String TAG = "CurfewAlarm";

    private CurfewAlarm() {}

    /** 注册/重排下一次宵禁闹钟（读取 GuardStore 中持久化的开关与时段）。 */
    public static void scheduleNext(Context c) {
        if (!GuardStore.getCurfewEnabled(c)) {
            cancel(c);
            return;
        }
        int startMin = GuardStore.getCurfewStartMin(c);
        long now = System.currentTimeMillis();
        long delay = CurfewAlarmScheduler.delayFromNow(now, startMin);
        long triggerAt = now + delay;

        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = pendingIntent(c);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                am.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            }
            Log.i(TAG, "scheduled curfew at " + triggerAt + " delay=" + delay
                    + "ms startMin=" + startMin + " enabled=true");
        } catch (SecurityException e) {
            Log.w(TAG, "schedule failed (rare on target SDK)", e);
        }
    }

    /** 取消闹钟（家长关闭宵禁时调用）。 */
    public static void cancel(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        try { am.cancel(pendingIntent(c)); } catch (Exception ignored) {}
        Log.i(TAG, "curfew alarm cancelled");
    }

    private static PendingIntent pendingIntent(Context c) {
        Intent i = new Intent(c, CurfewAlarmReceiver.class);
        i.setAction(ACTION_CURFEW_DUE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(c, REQ_CODE, i, flags);
    }
}
