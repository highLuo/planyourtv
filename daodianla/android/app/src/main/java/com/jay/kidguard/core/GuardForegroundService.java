package com.jay.kidguard.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * 前台守护服务（v2.2：唯一计时源 + 后台常驻）。
 *
 * 能力：
 *   - 解锁（USER_PRESENT）后自动开始累计，灭屏（SCREEN_OFF）立即结算并暂停；
 *   - 不需要打开 App；Activity 只读展示，不参与累计，杜绝双重计时；
 *   - 到点写 due_lock、宵禁写 curfew_armed，阻断期间不累计也不补计；
 *   - 前台通知 + START_STICKY + 开机/解锁/覆盖安装自启 + 系统精确闹钟。
 *
 * 能力边界（如实）：
 *   - Force Stop 后系统冻结服务/广播/闹钟，无法自动恢复（Android 硬限制）；
 *   - Android 10+ 后台启动 Activity 受限，可靠兜底为「落盘标记 + 常驻通知 + 下次进 App 即锁」。
 */
public class GuardForegroundService extends Service {

    public static final String ACTION_TICK = "com.jay.kidguard.TICK";
    private static final String CHANNEL_ID = "daodian_guard";
    private static final int NOTIF_ID = 1001;
    private static final long TICK_MS = UsageClockEngine.TICK_MS;
    private static final int PERSIST_EVERY_TICKS = 5;   // 每 5 秒落盘一次累计

    private final android.os.Handler handler = new android.os.Handler();
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            try { onTick(); } catch (Exception e) { Log.e("GuardService", "tick error", e); }
            handler.postDelayed(this, TICK_MS);
        }
    };

    private long lastTickElapsed = 0L;
    private boolean tracking = false;       // 已解锁 + 屏幕亮 + 自动计时开启
    private boolean blocked = false;        // 到点 / 宵禁中
    private int tickCount = 0;
    private BroadcastReceiver screenReceiver = null;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIF_ID, buildNotification(0, false));
        restoreRuntimeState();
        registerScreenEvents();
        lastTickElapsed = SystemClock.elapsedRealtime();
        handler.postDelayed(ticker, TICK_MS);
        CurfewAlarm.scheduleNext(this);
        Log.i("GuardService", "v2.2 foreground service started, auto-tracking=" + tracking);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 系统回收重建 / 外部再次 start：重排闹钟，并按当前屏幕状态重新判定计时
        CurfewAlarm.scheduleNext(this);
        if (!receiverRegistered()) registerScreenEvents();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(ticker);
        unregisterScreenEvents();
        super.onDestroy();
    }

    // ---------------- 状态恢复与屏幕事件 ----------------

    private void restoreRuntimeState() {
        Context c = getApplicationContext();
        String today = todayKey();
        GuardStore.ensureToday(c, today);
        boolean interactive = isInteractive();
        boolean userPresent = GuardStore.getTracking(c);   // 上次落盘的解锁态
        tracking = UsageClockEngine.tracking(userPresent, interactive, GuardStore.getAutoTrackEnabled(c));
        GuardStore.setTracking(c, tracking);
        blocked = computeBlocked();
        lastTickElapsed = SystemClock.elapsedRealtime();
    }

    private boolean receiverRegistered() { return screenReceiver != null; }

    private void registerScreenEvents() {
        if (screenReceiver != null) return;
        screenReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String a = intent == null ? null : intent.getAction();
                if (a == null) return;
                if (Intent.ACTION_USER_PRESENT.equals(a)) {
                    // 用户解锁完成 -> 开始计时（仅亮屏未解锁不计时）
                    boolean interactive = isInteractive();
                    tracking = UsageClockEngine.tracking(true, interactive, GuardStore.getAutoTrackEnabled(context));
                    GuardStore.setTracking(context, tracking);
                    lastTickElapsed = SystemClock.elapsedRealtime();
                    CurfewAlarm.scheduleNext(context);       // 解锁时校准闹钟
                    boolean nowBlocked = computeBlocked();
                    if (nowBlocked && !blocked) attemptLockScreen("SCREEN_UNLOCK_BLOCKED");
                    blocked = nowBlocked;
                    updateNotification(GuardStore.getDailyUsedMs(context));
                    Log.i("GuardService", "USER_PRESENT tracking=" + tracking + " blocked=" + blocked);
                } else if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                    // 灭屏：先结算残余时间，再暂停；灭屏期间绝不补计
                    settleElapsed();
                    tracking = false;
                    GuardStore.setTracking(context, false);
                    lastTickElapsed = SystemClock.elapsedRealtime();
                    updateNotification(GuardStore.getDailyUsedMs(context));
                    Log.i("GuardService", "SCREEN_OFF settled, tracking=false");
                } else if (Intent.ACTION_SCREEN_ON.equals(a)) {
                    // 仅亮屏（锁屏界面）不计时，只校准闹钟
                    CurfewAlarm.scheduleNext(context);
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_USER_PRESENT);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        try {
            registerReceiver(screenReceiver, f);
        } catch (Exception e) {
            Log.e("GuardService", "register screen receiver failed", e);
            screenReceiver = null;
        }
    }

    private void unregisterScreenEvents() {
        if (screenReceiver == null) return;
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
        screenReceiver = null;
    }

    /** 灭屏/状态切换时把不足一个 tick 的残余时间结算落盘。 */
    private void settleElapsed() {
        Context c = getApplicationContext();
        long now = SystemClock.elapsedRealtime();
        long delta = UsageClockEngine.tickDelta(tracking, blocked, now, lastTickElapsed);
        if (delta > 0) {
            long used = UsageClockEngine.accumulate(GuardStore.getDailyUsedMs(c), delta);
            GuardStore.setDailyUsedMs(c, used);
        }
        lastTickElapsed = now;
    }

    private boolean isInteractive() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return true;
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH
                ? pm.isInteractive() : pm.isScreenOn();
    }

    // ---------------- 计时主循环 ----------------

    private void onTick() {
        Context c = getApplicationContext();
        boolean wasBlocked = blocked;

        if (GuardStore.ensureToday(c, todayKey())) {
            // 跨日：重新按当前屏幕状态判定，清除上一日的阻断
            tracking = UsageClockEngine.tracking(GuardStore.getTracking(c), isInteractive(),
                    GuardStore.getAutoTrackEnabled(c));
            GuardStore.setTracking(c, tracking);
            blocked = false;
        }

        long now = SystemClock.elapsedRealtime();
        long delta = UsageClockEngine.tickDelta(tracking, blocked, now, lastTickElapsed);
        lastTickElapsed = now;

        long usedMs = GuardStore.getDailyUsedMs(c);
        if (delta > 0) usedMs = UsageClockEngine.accumulate(usedMs, delta);

        long capSec = GuardStore.getCapSec(c);
        long extSec = GuardStore.getExtSec(c);
        if (UsageClockEngine.shouldLock(usedMs, capSec, extSec) && !GuardStore.getDueLock(c)) {
            GuardStore.setDueLock(c, true);
            Log.i("GuardService", "AUDIT DUE_LOCK reached, usedMs=" + usedMs);
        }

        // 服务自身也要做宵禁兜底判定（闹钟被省电策略清理时仍能在进程存活期间锁住）
        Calendar cal = Calendar.getInstance();
        int nowMin = CurfewEngine.minuteOfDay(cal);
        boolean bypass = GuardStore.isCurfewBypassActive(c);
        if (!bypass && GuardStore.getCurfewEnabled(c)
                && CurfewEngine.isCurfew(nowMin, GuardStore.getCurfewStartMin(c), GuardStore.getCurfewEndMin(c))
                && !GuardStore.getCurfewArmed(c)) {
            GuardStore.setCurfewArmed(c, true);
            Log.i("GuardService", "AUDIT CURFEW armed by service tick");
        }

        blocked = computeBlocked();
        if (blocked && !wasBlocked) attemptLockScreen("BLOCK_BEGIN");

        if (++tickCount >= PERSIST_EVERY_TICKS) {
            tickCount = 0;
            GuardStore.setDailyUsedMs(c, usedMs);
        }
        updateNotification(usedMs);
    }

    private boolean computeBlocked() {
        Context c = getApplicationContext();
        boolean bypass = GuardStore.isCurfewBypassActive(c);
        Calendar cal = Calendar.getInstance();
        int nowMin = CurfewEngine.minuteOfDay(cal);
        return UsageClockEngine.blocking(nowMin,
                GuardStore.getCurfewStartMin(c), GuardStore.getCurfewEndMin(c),
                GuardStore.getCurfewEnabled(c) && !bypass,
                GuardStore.getDueLock(c),
                GuardStore.getCurfewArmed(c) && !bypass);
    }

    private void attemptLockScreen(String reason) {
        Log.i("GuardService", "attempt lock screen: " + reason);
        try {
            Intent i = new Intent(this, com.jay.kidguard.ui.MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra("due_lock", GuardStore.getDueLock(this));
            i.putExtra(CurfewAlarmReceiver.EXTRA_CURFEW_DUE,
                    GuardStore.getCurfewArmed(this) && !GuardStore.isCurfewBypassActive(this));
            startActivity(i);
        } catch (Exception e) {
            Log.i("GuardService", "bg start blocked, rely on flags + notification");
        }
    }

    private static String todayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date());
    }

    // ---------------- 通知 ----------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "到点啦守护", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("守护中通知，可隐藏但请勿关闭");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(long usedMs, boolean locked) {
        int usedMin = (int) (usedMs / 60000L);
        String state = locked ? "已锁定" : (tracking ? "自动计时中" : "已暂停（锁屏/灭屏）");
        Intent open = new Intent(this, com.jay.kidguard.ui.MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                        : PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle("到点啦守护中 · " + state)
                .setContentText("今日已用 " + usedMin + " 分钟 · 到点自动锁屏")
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(long usedMs) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(usedMs, blocked));
        } catch (Exception ignored) {}
    }

    /** 供外部（Activity/Receiver）启动服务。 */
    public static void start(Context c) {
        Intent i = new Intent(c, GuardForegroundService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            c.startForegroundService(i);
        } else {
            c.startService(i);
        }
    }
}
