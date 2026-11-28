package com.jay.kidguard.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 开机自启：重启后拉起前台守护服务，并重新注册宵禁闹钟（保证重启后依然到点锁屏）。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String a = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(a)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            Log.i("GuardBoot", "boot/replace, starting guard + re-arm curfew alarm");
            GuardForegroundService.start(context);
            CurfewAlarm.scheduleNext(context);
        }
    }
}
