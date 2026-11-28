package com.jay.kidguard.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 系统闹钟到点接收器（22 点到点触发）。
 *
 * 即使 App 进程被杀（划卡片/内存回收），AlarmManager 也会唤醒本接收器。到点后：
 *  1. 落盘 curfew_armed=true（下次进 App 立即锁）；
 *  2. 拉起前台守护服务；
 *  3. 尝试弹锁屏 Activity（MIUI 后台弹窗权限被拦则降级为常驻通知，点通知即锁）；
 *  4. 重排次日闹钟（保证天天到点）。
 */
public class CurfewAlarmReceiver extends BroadcastReceiver {

    public static final String EXTRA_CURFEW_DUE = "curfew_due";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !CurfewAlarm.ACTION_CURFEW_DUE.equals(intent.getAction())) {
            return;
        }
        String today = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                .format(new java.util.Date());
        GuardStore.ensureToday(context, today);

        // 仅当宵禁仍开启时才真正锁屏；关闭时闹钟本应已 cancel，这里再兜一层
        if (!GuardStore.getCurfewEnabled(context)) {
            Log.i("CurfewReceiver", "curfew disabled, ignore alarm");
            return;
        }

        GuardStore.setCurfewArmed(context, true);
        Log.i("CurfewReceiver", "AUDIT CURFEW_DUE armed=true at " + today);

        // 拉起前台服务（常驻通知 = 可靠提醒入口）
        GuardForegroundService.start(context);

        // 尝试直接弹锁屏（受后台启动限制，失败则靠通知 + armed 标记兜底）
        try {
            Intent i = new Intent(context, com.jay.kidguard.ui.MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra(EXTRA_CURFEW_DUE, true);
            context.startActivity(i);
            Log.i("CurfewReceiver", "launched lock activity directly");
        } catch (Exception e) {
            Log.i("CurfewReceiver", "bg start blocked, rely on notification + armed flag");
        }

        // 排次日闹钟：天天到点
        CurfewAlarm.scheduleNext(context);
    }
}
