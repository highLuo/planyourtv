package com.jay.kidguard.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 自愈广播：插电 / 网络恢复 / 解锁后拉起守护服务。
 *
 * 已有 BootReceiver 管开机，UserPresentReceiver 管解锁与闹钟重排；
 * 本接收器补齐「插电」「网络恢复」两个事件，提高被 Force Stop 后的恢复概率。
 *
 * 边界（如实）：用户主动 Force Stop 后 Android 会冻结静态广播，
 * 本接收器要等下一次系统事件（插电/网络变化/解锁）才可能触发，做不到立即恢复。
 */
public class HealReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String a = intent.getAction();
        DeviceGuardPolicy.HealEvent event = null;
        if (Intent.ACTION_POWER_CONNECTED.equals(a)) {
            event = DeviceGuardPolicy.HealEvent.POWER_CONNECTED;
        } else if ("android.net.conn.CONNECTIVITY_CHANGE".equals(a)) {
            event = DeviceGuardPolicy.HealEvent.CONNECTIVITY_RESTORED;
        }
        if (event == null || !DeviceGuardPolicy.shouldHeal(event)) return;

        Log.i("GuardHeal", "AUDIT " + DeviceGuardPolicy.auditTag(event));
        GuardForegroundService.start(context);
        CurfewAlarm.scheduleNext(context);
    }
}
