package com.jay.kidguard.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 开机/解锁/覆盖安装后校准宵禁闹钟。
 * 系统可能在内存紧张或省电策略下清理闹钟；用户每次解锁手机时重排一次，
 * 保证系统里始终有一个「下一次 22:00」的精确闹钟在排队。
 */
public class UserPresentReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String a = intent.getAction();
        if (Intent.ACTION_USER_PRESENT.equals(a)
                || Intent.ACTION_BOOT_COMPLETED.equals(a)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(a)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            Log.i("UserPresent", "re-arm curfew alarm on " + a);
            GuardForegroundService.start(context);
            CurfewAlarm.scheduleNext(context);
        }
    }
}
