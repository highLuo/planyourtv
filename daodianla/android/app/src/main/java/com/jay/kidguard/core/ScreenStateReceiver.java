package com.jay.kidguard.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 屏幕事件静态兜底接收器（v2.2）。
 * Android 8+ 隐式广播静态注册受限，主要手段是 GuardForegroundService 内动态注册；
 * 本接收器用于服务尚未启动的低版本设备/系统豁免场景：收到解锁或灭屏就拉起前台服务，
 * 由服务接管计时与闹钟校准。
 */
public class ScreenStateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String a = intent.getAction();
        if (Intent.ACTION_USER_PRESENT.equals(a) || Intent.ACTION_SCREEN_OFF.equals(a)) {
            Log.i("ScreenState", "boot guard service on " + a);
            GuardForegroundService.start(context);
            CurfewAlarm.scheduleNext(context);
        }
    }
}
