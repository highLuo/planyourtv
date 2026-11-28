package com.jay.kidguard.ui;

import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.jay.kidguard.R;
import com.jay.kidguard.core.AppLockEngine;
import com.jay.kidguard.core.CurfewAlarm;
import com.jay.kidguard.core.CurfewAlarmReceiver;
import com.jay.kidguard.core.CurfewEngine;
import com.jay.kidguard.core.DailyLimitEngine;
import com.jay.kidguard.core.ExtensionEngine;
import com.jay.kidguard.core.GuardForegroundService;
import com.jay.kidguard.core.GuardResurrectJob;
import com.jay.kidguard.core.GuardState;
import com.jay.kidguard.core.GuardStore;
import com.jay.kidguard.core.DeviceGuardPolicy;
import com.jay.kidguard.core.IconHideController;
import com.jay.kidguard.core.ParentPinEngine;
import com.jay.kidguard.core.ParentWebServer;
import com.jay.kidguard.core.PinGuard;
import com.jay.kidguard.core.QuestionValidator;
import com.jay.kidguard.core.RevisitEngine;
import com.jay.kidguard.core.VerdictEngine;
import com.jay.kidguard.data.BuiltinQuestionBank;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * 到点啦 —— v2.2 自动计时版（见 docs/13-screen-time-autotrack-design.md）。
 * 规则：解锁后自动累计、灭屏暂停，前台服务为唯一计时源（无需打开本 App）；
 * 到日上限弹题；答对+5分钟(每天≤4次=20分钟)；答错停止须家长PIN；
 * 满20分钟提示超时文案，PIN解锁一次+15分钟。设置隐藏（长按Logo+PIN）；
 * 前台服务保活+系统闹钟+到期落盘，进程重启可恢复锁屏。
 * UI 用代码构建，规避中文路径 aapt 资源问题。
 */
public class MainActivity extends AppCompatActivity {

    // ---------- 到点品牌配色 ----------
    private static final int C_PRIMARY      = 0xFF4A90E2;
    private static final int C_PRIMARY_DARK = 0xFF2E6FB7;
    private static final int C_ACCENT       = 0xFF7FB3F5;
    private static final int C_BG           = 0xFFF5F9FE;
    private static final int C_CARD         = 0xFFFFFFFF;
    private static final int C_TEXT         = 0xFF1F2D3D;
    private static final int C_SUB          = 0xFF6B7C93;
    private static final int C_OK           = 0xFF2EAD6B;
    private static final int C_WARN         = 0xFFF5A623;
    private static final int C_ERR          = 0xFFE55353;
    private static final int C_DIVIDER      = 0xFFE3ECF7;

    // ---------- 参数 ----------
    private static final int DAILY_CAP_WEEKDAY = 60;               // 工作日 60 分钟
    private static final int DAILY_CAP_HOLIDAY = 240;              // 节假日 240 分钟
    private static final int DEMO_CAP_SEC = 20;                    // 演示模式：20 秒到点
    private static final int DEMO_EXTEND_SEC = 6;                  // 演示模式：答对+6秒(代表5分钟)
    private static final int DEMO_UNLOCK_SEC = 15;                 // 演示模式：家长解锁+15秒
    private static final long QUIZ_REDELAY_MS = 800L;              // 答题后再出题延迟
    // 家长 PIN 统一由 ParentPinEngine 校验（v2.2）；App 打开密码由 AppLockEngine 负责
    private static final int CURFEW_START_MIN = CurfewEngine.DEFAULT_START_MIN;
    private static final int CURFEW_END_MIN = CurfewEngine.DEFAULT_END_MIN;
    private static final long LONG_PRESS_MS = 3000L;               // 设置隐藏入口长按时长

    // ---------- 运行时状态 ----------
    private ParentWebServer parentWebServer;   // v2.3 局域网家长端（默认关）
    private GuardState state = GuardState.IDLE;
    private boolean appUnlocked = false;
    private boolean demoMode = false;                // 正式版默认真实时长
    private long lastTickMs = 0;
    private long cooldownRemainMs = 0;
    private int wrongCount = 0;
    private int quizShown = 0;
    private int quizCorrect = 0;
    private BuiltinQuestionBank.Item currentQuestion;
    private String todayKey;
    private long dailyUsedMs = 0;
    private long dailyUsedSec = 0;
    private long extensionSec = 0;
    private int extensionCount = 0;
    private boolean holiday = false;
    // 宵禁配置
    private int curfewStartMin = CURFEW_START_MIN;
    private int curfewEndMin = CURFEW_END_MIN;
    private boolean curfewEnabled = true;
    private boolean curfewBypass = false;
    // 复访
    private long lastSessionEndWallMs = 0;
    private final android.os.Handler handler = new android.os.Handler();
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            onTick();
            handler.postDelayed(this, 200);
        }
    };

    // ---------- 视图 ----------
    private LinearLayout root;
    private TextView tvHeader, tvClock, tvStats, brandSub;
    private LinearLayout clockCard;
    private LinearLayout areaLock, areaIdle, areaCountdown, areaQuiz, areaCooldown,
            areaDailyLimit, areaEnd, areaCurfew, areaUsageStopped, areaParentUnlock;
    private EditText etAppPin;
    private TextView tvQuizMeta, tvQuizStem, tvQuizFeedback;
    private LinearLayout quizOptions;
    private TextView tvCooldownClock;
    private TextView tvDailyInfo;
    private TextView tvCurfewInfo;
    private EditText etPin;
    private EditText etStopPin;          // 停止使用页家长解锁 PIN
    private EditText etUnlockPin;        // 满20分钟家长解锁 PIN
    private LinearLayout demoPanel;
    private boolean demoExpanded = false;
    private int weekdayCap = DAILY_CAP_WEEKDAY;
    private int holidayCap = DAILY_CAP_HOLIDAY;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        todayKey = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date());
        holiday = isWeekend();
        GuardStore.ensureToday(this, todayKey);
        // v2.3：首次启动把明文 PIN 900408/890408 迁移为 PBKDF2 哈希（老用户不失效）
        boolean newlyMigrated = PinGuard.migrateIfNeeded(this);
        // v2.1：宵禁开关/时段从持久化恢复（杀进程/重启后依然保留用户设置）
        curfewEnabled = GuardStore.getCurfewEnabled(this);
        curfewStartMin = GuardStore.getCurfewStartMin(this);
        curfewEndMin = GuardStore.getCurfewEndMin(this);
        // v2.2：家长 PIN 临时解除宵禁 15 分钟有效，落盘后服务与 Activity 口径一致
        curfewBypass = GuardStore.isCurfewBypassActive(this);
        // 从持久化恢复当日状态（进程重启不丢）
        dailyUsedMs = GuardStore.getDailyUsedMs(this);
        dailyUsedSec = DailyLimitEngine.accumulateSeconds(dailyUsedMs);
        extensionSec = GuardStore.getExtSec(this);
        extensionCount = GuardStore.getExtCount(this);
        lastSessionEndWallMs = GuardStore.getLastEndMs(this);
        demoMode = GuardStore.getForeground(this) && GuardStore.getCapSec(this) == DEMO_CAP_SEC;

        buildUI();
        GuardForegroundService.start(this);   // 启动前台守护
        // v2.4：排周期兜底任务（15min, persisted），被杀后下次系统事件/周期唤醒自愈
        GuardResurrectJob.schedule(this);

        // v2.3：局域网家长端按持久化开关恢复（进程重启后保持家长设置）
        if (GuardStore.isWebEnabled(this)) {
            parentWebServer = new ParentWebServer(this);
            parentWebServer.start();
        }

        // v2.3：首次迁移后展示一次性恢复码（只显示一次，之后只存哈希）
        if (newlyMigrated) {
            final String code = PinGuard.LastRecoveryCode.get();
            if (code != null) {
                new AlertDialog.Builder(this)
                        .setTitle("请保存家长恢复码")
                        .setMessage("恢复码（12 位）：" + code + "\n\n忘记 PIN 时可用它重置。此码只显示这一次，请拍照保存。")
                        .setPositiveButton("已保存", (d, w) -> PinGuard.LastRecoveryCode.clear())
                        .setCancelable(false)
                        .show();
            }
        }

        appUnlocked = false;
        // 初始只显示打开密码锁屏页：所有业务区域必须显式 GONE，否则叠加显示（真机发现的 bug）
        areaLock.setVisibility(View.VISIBLE);
        areaIdle.setVisibility(View.GONE);
        areaCountdown.setVisibility(View.GONE);
        areaQuiz.setVisibility(View.GONE);
        areaUsageStopped.setVisibility(View.GONE);
        areaParentUnlock.setVisibility(View.GONE);
        areaCooldown.setVisibility(View.GONE);
        areaDailyLimit.setVisibility(View.GONE);
        areaEnd.setVisibility(View.GONE);
        areaCurfew.setVisibility(View.GONE);
        tvClock.setVisibility(View.GONE);
        tvStats.setVisibility(View.GONE);
        // 锁屏态：隐藏计时卡片与"长按Logo进设置"提示（避免向孩子暴露隐藏入口）
        if (clockCard != null) clockCard.setVisibility(View.GONE);
        if (brandSub != null) brandSub.setVisibility(View.GONE);
        lastTickMs = SystemClock.elapsedRealtime();
        handler.postDelayed(ticker, 200);

        // 若后台服务已写「到点锁屏」标记，解锁后直接进门禁，不让孩子绕开
        if (getIntent() != null && getIntent().getBooleanExtra("due_lock", false)) {
            GuardStore.setDueLock(this, true);
        }
        // v2.1：系统闹钟到点触发（进程被杀后由 AlarmManager 拉起本页），落盘 armed 标记
        if (getIntent() != null && getIntent().getBooleanExtra(CurfewAlarmReceiver.EXTRA_CURFEW_DUE, false)) {
            GuardStore.setCurfewArmed(this, true);
        }
        // 每次进入都校准一次系统闹钟（防止被打断后次日不响）
        CurfewAlarm.scheduleNext(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        GuardStore.setForeground(this, true);   // 前台计时归属 Activity
        lastTickMs = SystemClock.elapsedRealtime();
        // 若服务在后台判定到点，进来立即锁屏
        if (appUnlocked && GuardStore.getDueLock(this)) {
            GuardStore.setDueLock(this, false);
            enterDueGate("DUE_LOCK_RESTORED");
        }
        // v2.1：系统闹钟已到点（armed），进来立即进宵禁锁屏，孩子无法绕开
        if (appUnlocked && GuardStore.getCurfewArmed(this)
                && state != GuardState.CURFEW_LOCKED) {
            curfewBypass = false;
            transition(GuardState.CURFEW_LOCKED, "CURFEW_ALARM_RESTORED");
        }
    }

    @Override
    protected void onPause() {
        GuardStore.setForeground(this, false);  // 后台计时归属 Service
        GuardStore.setDailyUsedMs(this, dailyUsedMs);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (appUnlocked) recordSessionEnd();
        handler.removeCallbacks(ticker);
        if (parentWebServer != null) { parentWebServer.stop(); parentWebServer = null; }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (!appUnlocked) {
            Toast.makeText(this, "请输入打开密码", Toast.LENGTH_SHORT).show();
            return;
        }
        if (state.isLocked()) {
            Toast.makeText(this, "完成本题/达到条件后才能继续", Toast.LENGTH_SHORT).show();
            return;
        }
        super.onBackPressed();
    }

    // ================= UI 构建 =================
    private void buildUI() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setGravity(Gravity.CENTER_HORIZONTAL);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(C_BG);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(22), dp(20), dp(36));

        // ---- App 打开锁屏 ----
        areaLock = new LinearLayout(this);
        areaLock.setOrientation(LinearLayout.VERTICAL);
        areaLock.setGravity(Gravity.CENTER_HORIZONTAL);
        areaLock.setBackgroundColor(C_BG);
        areaLock.setPadding(dp(28), dp(56), dp(28), dp(40));
        TextView lockLogo = text("到", 30, C_CARD, true);
        lockLogo.setGravity(Gravity.CENTER);
        lockLogo.setBackground(circle(C_PRIMARY, 84));
        areaLock.addView(centered(lockLogo, 84, 84));
        TextView lockTitle = text("到点啦", 23, C_PRIMARY_DARK, true);
        lockTitle.setGravity(Gravity.CENTER);
        areaLock.addView(margin(lockTitle, 0, 20, 0, 0));
        TextView lockSlogan = text("孩子用机有度 · 家长守护无忧", 13, C_SUB, false);
        lockSlogan.setGravity(Gravity.CENTER);
        areaLock.addView(margin(lockSlogan, 0, 6, 0, 0));
        LinearLayout lockCard = card(22);
        TextView lockHint = text("请输入 App 打开密码", 15, C_TEXT, true);
        lockHint.setGravity(Gravity.CENTER);
        lockCard.addView(lockHint);
        etAppPin = pinInput("6 位打开密码");
        lockCard.addView(margin(etAppPin, 0, 16, 0, 0));
        Button btnUnlock = button("解  锁", C_PRIMARY);
        btnUnlock.setOnClickListener(v -> tryUnlock());
        lockCard.addView(margin(btnUnlock, 0, 16, 0, 0));
        areaLock.addView(margin(lockCard, 0, 30, 0, 0));
        TextView lockFoot = text("密码由家长设置（默认 900408）", 12, C_SUB, false);
        lockFoot.setGravity(Gravity.CENTER);
        areaLock.addView(margin(lockFoot, 0, 18, 0, 0));
        content.addView(areaLock);

        // ---- 品牌头（Logo 长按 3 秒 = 隐藏的家长设置入口）----
        LinearLayout brand = new LinearLayout(this);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        TextView brandIcon = text("到", 20, C_CARD, true);
        brandIcon.setGravity(Gravity.CENTER);
        brandIcon.setBackground(circle(C_PRIMARY, 46));
        brandIcon.setOnLongClickListener(v -> {
            askParentPinThen("长按验证家长身份，进入设置", () -> showParentSettings());
            return true;
        });
        brand.addView(centered(brandIcon, 46, 46));
        LinearLayout brandText = new LinearLayout(this);
        brandText.setOrientation(LinearLayout.VERTICAL);
        tvHeader = text("到点啦", 19, C_PRIMARY_DARK, true);
        brandText.addView(tvHeader);
        brandSub = text("长按 Logo 3 秒 · 家长设置", 11, C_SUB, false);
        brandText.addView(margin(brandSub, 0, 2, 0, 0));
        brand.addView(margin(brandText, 12, 0, 0, 0));
        content.addView(brand);

        // ---- 计时卡片 ----
        clockCard = card(18);
        tvClock = text("", 42, C_PRIMARY_DARK, true);
        tvClock.setGravity(Gravity.CENTER);
        tvClock.setTypeface(Typeface.DEFAULT_BOLD);
        clockCard.addView(tvClock);
        tvStats = text("", 13, C_SUB, false);
        tvStats.setGravity(Gravity.CENTER);
        clockCard.addView(margin(tvStats, 0, 8, 0, 0));
        content.addView(margin(clockCard, 0, 16, 0, 0));

        // ---- 首页 ----
        areaIdle = new LinearLayout(this);
        areaIdle.setOrientation(LinearLayout.VERTICAL);
        LinearLayout welcome = card(18);
        TextView welcomeTitle = text("今天也要合理使用手机哦", 16, C_PRIMARY_DARK, true);
        welcome.addView(welcomeTitle);
        TextView welcomeBody = text("解锁后自动计时，锁屏/灭屏自动暂停，无需打开本 App。\n到点后弹出一道初中题：答对奖励 5 分钟（每天最多 4 次共 20 分钟）；\n答错立即停止，需家长 PIN 解锁。", 13, C_SUB, false);
        welcome.addView(margin(welcomeBody, 0, 10, 0, 0));
        areaIdle.addView(welcome);

        LinearLayout mainActions = card(18);
        final Button btnStart = button("▶  开始使用", C_PRIMARY);
        btnStart.setOnClickListener(v -> startSession());
        mainActions.addView(btnStart);
        areaIdle.addView(margin(mainActions, 0, 14, 0, 0));

        // 演示/调试工具（折叠，家长设置里才出现，首页仅保留可折叠入口供真机验证）
        final Button btnDemoTools = ghostButton("⚙  演示与调试工具（展开）", C_SUB);
        btnDemoTools.setOnClickListener(v -> {
            demoExpanded = !demoExpanded;
            demoPanel.setVisibility(demoExpanded ? View.VISIBLE : View.GONE);
            btnDemoTools.setText(demoExpanded ? "⚙  收起演示与调试工具" : "⚙  演示与调试工具（展开）");
        });
        areaIdle.addView(margin(btnDemoTools, 0, 14, 0, 0));

        demoPanel = new LinearLayout(this);
        demoPanel.setOrientation(LinearLayout.VERTICAL);
        demoPanel.setVisibility(View.GONE);
        final Button btnDemo = button("演示模式：关（真实时长）", C_ACCENT);
        btnDemo.setOnClickListener(v -> {
            demoMode = !demoMode;
            applySessionParams();
            btnDemo.setText(demoMode ? "演示模式：开（20秒到点/+6秒/+15秒解锁）" : "演示模式：关（真实时长）");
            Toast.makeText(this, demoMode ? "演示加速已开" : "真实时长已启用", Toast.LENGTH_SHORT).show();
        });
        demoPanel.addView(btnDemo);
        final Button btnCurfewTest = button("测试宵禁锁屏（立即）", C_ERR);
        btnCurfewTest.setOnClickListener(v -> transition(GuardState.CURFEW_LOCKED, "CURFEW_TEST"));
        demoPanel.addView(margin(btnCurfewTest, 0, 10, 0, 0));
        // v2.1 验证用：10 秒后发系统闹钟广播，用来验证「杀进程后到点仍锁屏」
        final Button btnAlarmTest = button("测试闹钟（10秒后·验证杀进程生效）", C_WARN);
        btnAlarmTest.setOnClickListener(v -> {
            GuardStore.setCurfewEnabled(this, true);
            GuardStore.setCurfewArmed(this, false);
            android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(ALARM_SERVICE);
            android.content.Intent ai = new android.content.Intent(this, CurfewAlarmReceiver.class);
            ai.setAction(CurfewAlarm.ACTION_CURFEW_DUE);
            int fl = android.app.PendingIntent.FLAG_UPDATE_CURRENT;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M)
                fl |= android.app.PendingIntent.FLAG_IMMUTABLE;
            android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(
                    this, 9102, ai, fl);
            long at = System.currentTimeMillis() + 10_000L;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M)
                am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
            else
                am.set(android.app.AlarmManager.RTC_WAKEUP, at, pi);
            Toast.makeText(this, "已设 10 秒闹钟：现在划掉 App/清理后台，看是否到点自动锁屏", Toast.LENGTH_LONG).show();
        });
        demoPanel.addView(margin(btnAlarmTest, 0, 10, 0, 0));
        final Button btnDueTest = button("测试到点弹题（立即）", C_WARN);
        btnDueTest.setOnClickListener(v -> enterDueGate("DEMO_BUTTON"));
        demoPanel.addView(margin(btnDueTest, 0, 10, 0, 0));
        final Button btnCapTest = button("测试满20分钟超时提示", C_ERR);
        btnCapTest.setOnClickListener(v -> {
            extensionCount = ExtensionEngine.MAX_EXTEND_COUNT;
            GuardStore.setExtCount(this, extensionCount);
            transition(GuardState.PARENT_UNLOCK_REQUIRED, "DEMO_CAP");
        });
        demoPanel.addView(margin(btnCapTest, 0, 10, 0, 0));
        final Button btnReset = button("清除当日数据（演示复位）", C_SUB);
        btnReset.setOnClickListener(v -> {
            GuardStore.clearAll(this);
            dailyUsedMs = 0; dailyUsedSec = 0; extensionSec = 0; extensionCount = 0;
            Toast.makeText(this, "当日数据已清除", Toast.LENGTH_SHORT).show();
            updateStats();
        });
        demoPanel.addView(margin(btnReset, 0, 10, 0, 0));
        areaIdle.addView(margin(demoPanel, 0, 10, 0, 0));
        content.addView(margin(areaIdle, 0, 20, 0, 0));

        // ---- 倒计时 ----
        areaCountdown = new LinearLayout(this);
        areaCountdown.setOrientation(LinearLayout.VERTICAL);
        areaCountdown.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout cdCard = card(20);
        TextView cdBadge = badge("使用中", C_OK);
        cdBadge.setGravity(Gravity.CENTER);
        cdCard.addView(centered(cdBadge, -1, -2));
        TextView cdTip = text("到点会弹出题目，答对奖励 5 分钟", 14, C_SUB, false);
        cdTip.setGravity(Gravity.CENTER);
        cdCard.addView(margin(cdTip, 0, 14, 0, 0));
        Button btnEnd = button("结束使用", C_SUB);
        btnEnd.setOnClickListener(v -> confirmEndSession());
        cdCard.addView(margin(btnEnd, 0, 20, 0, 0));
        areaCountdown.addView(cdCard);
        content.addView(margin(areaCountdown, 0, 20, 0, 0));

        // ---- 答题锁（到点门禁）----
        areaQuiz = new LinearLayout(this);
        areaQuiz.setOrientation(LinearLayout.VERTICAL);
        LinearLayout quizCard = card(20);
        tvQuizMeta = text("", 13, C_ERR, true);
        tvQuizMeta.setGravity(Gravity.CENTER);
        quizCard.addView(tvQuizMeta);
        TextView quizRule = text(getString(R.string.quiz_due_title), 14, C_PRIMARY_DARK, false);
        quizRule.setGravity(Gravity.CENTER);
        quizCard.addView(margin(quizRule, 0, 8, 0, 0));
        tvQuizStem = text("", 18, C_TEXT, false);
        tvQuizStem.setBackgroundColor(C_BG);
        GradientDrawable stemBg = new GradientDrawable();
        stemBg.setColor(C_BG);
        stemBg.setCornerRadius(dp(12));
        tvQuizStem.setBackground(stemBg);
        tvQuizStem.setPadding(dp(14), dp(16), dp(14), dp(16));
        quizCard.addView(margin(tvQuizStem, 0, 14, 0, 0));
        quizOptions = new LinearLayout(this);
        quizOptions.setOrientation(LinearLayout.VERTICAL);
        quizCard.addView(margin(quizOptions, 0, 16, 0, 0));
        tvQuizFeedback = text("", 13, C_SUB, false);
        tvQuizFeedback.setGravity(Gravity.CENTER);
        quizCard.addView(margin(tvQuizFeedback, 0, 14, 0, 0));
        areaQuiz.addView(quizCard);
        content.addView(margin(areaQuiz, 0, 16, 0, 0));

        // ---- 答错停止使用（须家长PIN）----
        areaUsageStopped = new LinearLayout(this);
        areaUsageStopped.setOrientation(LinearLayout.VERTICAL);
        LinearLayout stopCard = card(24);
        TextView stopIcon = text("⛔", 40, C_ERR, false);
        stopIcon.setGravity(Gravity.CENTER);
        stopCard.addView(stopIcon);
        TextView stopTitle = text(getString(R.string.usage_stopped_title), 20, C_ERR, true);
        stopTitle.setGravity(Gravity.CENTER);
        stopCard.addView(margin(stopTitle, 0, 12, 0, 0));
        TextView stopBody = text(getString(R.string.usage_stopped_body), 14, C_TEXT, false);
        stopBody.setGravity(Gravity.CENTER);
        stopCard.addView(margin(stopBody, 0, 8, 0, 0));
        etStopPin = pinInput("家长 PIN 解锁");
        stopCard.addView(margin(etStopPin, 0, 18, 0, 0));
        Button btnStopUnlock = button("家长解锁并恢复使用", C_PRIMARY);
        btnStopUnlock.setOnClickListener(v -> onParentUnlockFromStop());
        stopCard.addView(margin(btnStopUnlock, 0, 12, 0, 0));
        areaUsageStopped.addView(stopCard);
        content.addView(margin(areaUsageStopped, 0, 20, 0, 0));

        // ---- 满20分钟超时（用户指定文案）----
        areaParentUnlock = new LinearLayout(this);
        areaParentUnlock.setOrientation(LinearLayout.VERTICAL);
        LinearLayout puCard = card(24);
        TextView puIcon = text("⏰", 40, C_ERR, false);
        puIcon.setGravity(Gravity.CENTER);
        puCard.addView(puIcon);
        TextView puMsg = text(getString(R.string.overtime_parent_required), 18, C_ERR, true);
        puMsg.setGravity(Gravity.CENTER);
        puCard.addView(margin(puMsg, 0, 16, 0, 0));
        TextView puSub = text(getString(R.string.parent_unlock_hint), 13, C_SUB, false);
        puSub.setGravity(Gravity.CENTER);
        puCard.addView(margin(puSub, 0, 10, 0, 0));
        etUnlockPin = pinInput("家长 PIN 解锁");
        puCard.addView(margin(etUnlockPin, 0, 16, 0, 0));
        Button btnPuUnlock = button("家长解锁（+15 分钟）", C_PRIMARY);
        btnPuUnlock.setOnClickListener(v -> onParentUnlockFromCap());
        puCard.addView(margin(btnPuUnlock, 0, 12, 0, 0));
        areaParentUnlock.addView(puCard);
        content.addView(margin(areaParentUnlock, 0, 20, 0, 0));

        // ---- 冷却（兼容保留）----
        areaCooldown = new LinearLayout(this);
        areaCooldown.setOrientation(LinearLayout.VERTICAL);
        areaCooldown.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout coolCard = card(24);
        TextView coolIcon = text("⏳", 40, C_WARN, false);
        coolIcon.setGravity(Gravity.CENTER);
        coolCard.addView(coolIcon);
        TextView cdDesc = text("休息一下，冷却结束后自动恢复", 15, C_TEXT, true);
        cdDesc.setGravity(Gravity.CENTER);
        coolCard.addView(margin(cdDesc, 0, 12, 0, 0));
        tvCooldownClock = text("00:10", 42, C_ERR, true);
        tvCooldownClock.setGravity(Gravity.CENTER);
        coolCard.addView(margin(tvCooldownClock, 0, 16, 0, 0));
        areaCooldown.addView(coolCard);
        content.addView(margin(areaCooldown, 0, 20, 0, 0));

        // ---- 日上限（兼容保留）----
        areaDailyLimit = new LinearLayout(this);
        areaDailyLimit.setOrientation(LinearLayout.VERTICAL);
        LinearLayout dlCard = card(22);
        TextView dlIcon = text("⏰", 36, C_ERR, false);
        dlIcon.setGravity(Gravity.CENTER);
        dlCard.addView(centered(dlIcon, -1, -2));
        TextView dlTitle = text("今日使用已达上限", 20, C_ERR, true);
        dlTitle.setGravity(Gravity.CENTER);
        dlCard.addView(margin(dlTitle, 0, 8, 0, 0));
        tvDailyInfo = text("", 13, C_SUB, false);
        tvDailyInfo.setGravity(Gravity.CENTER);
        dlCard.addView(margin(tvDailyInfo, 0, 8, 0, 0));
        etPin = pinInput("6 位家长 PIN");
        dlCard.addView(margin(etPin, 0, 4, 0, 0));
        Button btnPin = button("确认追加 " + PIN_EXTENSION_MIN + " 分钟", C_PRIMARY);
        btnPin.setOnClickListener(v -> onDailyPin());
        dlCard.addView(margin(btnPin, 0, 14, 0, 0));
        areaDailyLimit.addView(dlCard);
        content.addView(margin(areaDailyLimit, 0, 20, 0, 0));

        // ---- 结束 ----
        areaEnd = new LinearLayout(this);
        areaEnd.setOrientation(LinearLayout.VERTICAL);
        LinearLayout endCard = card(24);
        TextView endIcon = text("✅", 38, C_OK, false);
        endIcon.setGravity(Gravity.CENTER);
        endCard.addView(endIcon);
        TextView endTitle = text("本次已结束，请把手机交给家长", 16, C_PRIMARY_DARK, true);
        endTitle.setGravity(Gravity.CENTER);
        endCard.addView(margin(endTitle, 0, 12, 0, 0));
        areaEnd.addView(endCard);
        content.addView(margin(areaEnd, 0, 20, 0, 0));

        // ---- 宵禁锁 ----
        areaCurfew = new LinearLayout(this);
        areaCurfew.setOrientation(LinearLayout.VERTICAL);
        areaCurfew.setGravity(Gravity.CENTER_HORIZONTAL);
        GradientDrawable curfewBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF1F2D3D, 0xFF152134});
        curfewBg.setCornerRadius(dp(18));
        areaCurfew.setBackground(curfewBg);
        areaCurfew.setPadding(dp(20), dp(36), dp(20), dp(32));
        TextView curfewIcon = text("🌙", 42, C_CARD, false);
        curfewIcon.setGravity(Gravity.CENTER);
        areaCurfew.addView(curfewIcon);
        TextView curfewTitle = text("已过最晚使用时间", 22, C_CARD, true);
        curfewTitle.setGravity(Gravity.CENTER);
        areaCurfew.addView(margin(curfewTitle, 0, 12, 0, 0));
        tvCurfewInfo = text("", 14, 0xFFD7E2F0, false);
        tvCurfewInfo.setGravity(Gravity.CENTER);
        areaCurfew.addView(margin(tvCurfewInfo, 0, 8, 0, 0));
        TextView curfewAllow = text("当前仅允许：通话、短信\n全局限制其他应用需在系统设置开启无障碍服务/应用锁", 12, 0xFF9FB2CC, false);
        curfewAllow.setGravity(Gravity.CENTER);
        areaCurfew.addView(margin(curfewAllow, 0, 14, 0, 0));
        Button btnCall = button("拨打电话", C_OK);
        btnCall.setOnClickListener(v -> startActivity(new android.content.Intent(android.content.Intent.ACTION_DIAL)));
        areaCurfew.addView(margin(btnCall, 0, 22, 0, 0));
        Button btnSms = button("发送短信", C_ACCENT);
        btnSms.setOnClickListener(v -> {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_SENDTO);
            i.setData(android.net.Uri.parse("smsto:"));
            try { startActivity(i); } catch (Exception e) { Toast.makeText(this, "未找到短信应用", Toast.LENGTH_SHORT).show(); }
        });
        areaCurfew.addView(margin(btnSms, 0, 10, 0, 0));
        final EditText etCurfewPin = pinInput("家长 PIN 临时解除");
        areaCurfew.addView(margin(etCurfewPin, 0, 24, 0, 0));
        Button btnCurfewUnlock = button("家长解除（本次）", C_PRIMARY);
        btnCurfewUnlock.setOnClickListener(v -> {
            if (PinGuard.verify(this, PinGuard.Kind.PARENT, etCurfewPin.getText().toString().trim())) {
                curfewBypass = true;
                GuardStore.setCurfewArmed(this, false);  // 清本次到点标记（次日闹钟仍在）
                GuardStore.setCurfewBypassUntilMs(this,
                        ParentPinEngine.bypassUntilMs(System.currentTimeMillis())); // 15 分钟豁免，服务同步
                android.util.Log.i("KidGuard", "AUDIT CURFEW_BYPASS by parent PIN (15min)");
                Toast.makeText(this, "已临时解除宵禁", Toast.LENGTH_SHORT).show();
                transition(GuardState.IDLE, "CURFEW_PARENT_BYPASS");
            } else etCurfewPin.setError("PIN 错误");
        });
        areaCurfew.addView(margin(btnCurfewUnlock, 0, 10, 0, 0));
        content.addView(margin(areaCurfew, 0, 16, 0, 0));

        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        setContentView(root);
    }

    private static final int PIN_EXTENSION_MIN = 15;

    // ================= 会话参数 =================
    private void applySessionParams() {
        if (demoMode) {
            GuardStore.setCapSec(this, DEMO_CAP_SEC);
            GuardStore.setExtendPerSec(this, DEMO_EXTEND_SEC);
            GuardStore.setUnlockGrantSec(this, DEMO_UNLOCK_SEC);
        } else {
            long capSec = (long) (holiday ? holidayCap : weekdayCap) * 60L;
            GuardStore.setCapSec(this, capSec);
            GuardStore.setExtendPerSec(this, ExtensionEngine.grantSeconds());
            GuardStore.setUnlockGrantSec(this, ExtensionEngine.parentUnlockGrantSeconds());
        }
    }

    // ================= 打开密码 =================
    private void tryUnlock() {
        String input = etAppPin.getText().toString().trim();
        if (!AppLockEngine.isSixDigits(input)) { etAppPin.setError("请输入 6 位数字密码"); return; }
        if (PinGuard.isLocked(this)) {
            etAppPin.setError("密码错误次数过多，请 " + PinGuard.remainingLockSeconds(this) + " 秒后重试");
            android.util.Log.i("KidGuard", "AUDIT APP_UNLOCK_LOCKED");
            return;
        }
        if (!PinGuard.verify(this, PinGuard.Kind.APP, input)) {
            etAppPin.setError("密码错误");
            android.util.Log.i("KidGuard", "AUDIT APP_UNLOCK_FAILED");
            return;
        }
        appUnlocked = true;
        android.util.Log.i("KidGuard", "AUDIT APP_UNLOCK_OK");
        etAppPin.setText("");
        areaLock.setVisibility(View.GONE);
        tvClock.setVisibility(View.VISIBLE);
        tvStats.setVisibility(View.VISIBLE);
        if (clockCard != null) clockCard.setVisibility(View.VISIBLE);
        if (brandSub != null) brandSub.setVisibility(View.VISIBLE);
        transition(GuardState.IDLE, "APP_UNLOCKED");
        if (GuardStore.getDueLock(this)) {
            GuardStore.setDueLock(this, false);
            enterDueGate("DUE_LOCK_AFTER_UNLOCK");
        }
    }

    // ================= 状态机 =================
    private void transition(GuardState next, String reason) {
        state = next;
        lastTickMs = SystemClock.elapsedRealtime();
        android.util.Log.i("KidGuard", "STATE -> " + next + " | reason=" + reason);
        refreshVisibility();
    }

    private void refreshVisibility() {
        areaIdle.setVisibility(state == GuardState.IDLE ? View.VISIBLE : View.GONE);
        areaCountdown.setVisibility(state == GuardState.COUNTDOWN ? View.VISIBLE : View.GONE);
        areaQuiz.setVisibility(state == GuardState.QUIZ_LOCKED ? View.VISIBLE : View.GONE);
        areaUsageStopped.setVisibility(state == GuardState.USAGE_STOPPED ? View.VISIBLE : View.GONE);
        areaParentUnlock.setVisibility(state == GuardState.PARENT_UNLOCK_REQUIRED ? View.VISIBLE : View.GONE);
        areaCooldown.setVisibility(state == GuardState.COOLDOWN_10MIN ? View.VISIBLE : View.GONE);
        areaDailyLimit.setVisibility(state == GuardState.DAILY_LIMIT_REACHED ? View.VISIBLE : View.GONE);
        areaEnd.setVisibility(state == GuardState.SESSION_END ? View.VISIBLE : View.GONE);
        areaCurfew.setVisibility(state == GuardState.CURFEW_LOCKED ? View.VISIBLE : View.GONE);
        if (state == GuardState.CURFEW_LOCKED) {
            tvCurfewInfo.setText("最晚时间 " + CurfewEngine.formatTime(curfewStartMin)
                    + " 至次日 " + CurfewEngine.formatTime(curfewEndMin) + "，请离开了");
        }
        if (state == GuardState.QUIZ_LOCKED) renderQuestion();
        if (state == GuardState.COOLDOWN_10MIN) cooldownRemainMs = 10000L;
        updateStats();
    }

    private void startSession() {
        String now = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date());
        if (DailyLimitEngine.isNewDay(now, todayKey)) {
            todayKey = now;
            GuardStore.ensureToday(this, todayKey);
            dailyUsedMs = 0; dailyUsedSec = 0; extensionSec = 0; extensionCount = 0;
            holiday = isWeekend();
        }
        // 复访判定（保留）
        long wallNow = System.currentTimeMillis();
        if (lastSessionEndWallMs > 0 && RevisitEngine.revisitReached(wallNow - lastSessionEndWallMs)) {
            android.util.Log.i("KidGuard", "AUDIT REVISIT enforced");
        }
        lastSessionEndWallMs = 0;
        GuardStore.setLastEndMs(this, 0L);
        GuardStore.setSessionActive(this, true);
        GuardStore.setDueLock(this, false);
        applySessionParams();
        wrongCount = 0;
        quizShown = 0;
        quizCorrect = 0;
        transition(GuardState.COUNTDOWN, "SESSION_START");
    }

    private void confirmEndSession() {
        new AlertDialog.Builder(this)
                .setTitle("结束使用").setMessage("确定结束本次使用吗？")
                .setPositiveButton("确定", (d, w) -> {
                    recordSessionEnd();
                    GuardStore.setSessionActive(this, false);
                    transition(GuardState.SESSION_END, "SESSION_END");
                })
                .setNegativeButton("取消", null).show();
    }

    private void recordSessionEnd() {
        lastSessionEndWallMs = System.currentTimeMillis();
        GuardStore.setLastEndMs(this, lastSessionEndWallMs);
    }

    /** 到点门禁：满 4 次 -> 家长解锁页；否则弹题。 */
    private void enterDueGate(String reason) {
        GuardStore.setSessionActive(this, false);
        if (extensionCount >= ExtensionEngine.MAX_EXTEND_COUNT) {
            transition(GuardState.PARENT_UNLOCK_REQUIRED, reason + "_CAP");
        } else {
            openQuiz(reason);
        }
    }

    private void onTick() {
        long now = SystemClock.elapsedRealtime();
        long delta = now - lastTickMs;
        lastTickMs = now;
        if (!appUnlocked) return;

        // v2.2：计时权威在 GuardForegroundService，Activity 只读落盘值，彻底消除双重累计。
        // 不打开本 App 时服务也在解锁后自动累计，进来即可看到真实结果。
        dailyUsedMs = GuardStore.getDailyUsedMs(this);
        dailyUsedSec = DailyLimitEngine.accumulateSeconds(dailyUsedMs);
        extensionSec = GuardStore.getExtSec(this);
        extensionCount = GuardStore.getExtCount(this);

        // 宵禁最高优先级（家长 PIN 临时豁免 15 分钟，落盘口径与服务一致）
        Calendar cal = Calendar.getInstance();
        int nowMin = CurfewEngine.minuteOfDay(cal);
        CurfewEngine.Status curfew = CurfewEngine.evaluate(nowMin, curfewStartMin, curfewEndMin);
        boolean bypassActive = GuardStore.isCurfewBypassActive(this);
        if (curfewEnabled && !bypassActive
                && (curfew.inCurfew || GuardStore.getCurfewArmed(this))
                && state != GuardState.CURFEW_LOCKED) {
            transition(GuardState.CURFEW_LOCKED, "CURFEW_REACHED");
            return;
        }
        if (!curfew.inCurfew && curfewBypass && !bypassActive) curfewBypass = false;

        if (state == GuardState.COUNTDOWN) {
            long capSec = GuardStore.getCapSec(this) + extensionSec;
            if (dailyUsedSec >= capSec) {
                enterDueGate("DAILY_LIMIT_REACHED");
                return;
            }
            updateClock(capSec);
        } else if (state == GuardState.COOLDOWN_10MIN) {
            cooldownRemainMs -= delta;
            if (cooldownRemainMs <= 0) transition(GuardState.COUNTDOWN, "COOLDOWN_END");
            else tvCooldownClock.setText(fmtMs(cooldownRemainMs));
        }
    }

    private void openQuiz(String reason) {
        currentQuestion = BuiltinQuestionBank.nextByPoint(
                currentQuestion == null ? BuiltinQuestionBank.first().point : currentQuestion.point,
                currentQuestion == null ? "" : currentQuestion.id);
        transition(GuardState.QUIZ_LOCKED, reason);
    }

    private void renderQuestion() {
        QuestionValidator.QuestionView qv = BuiltinQuestionBank.childView(currentQuestion);
        tvQuizMeta.setText("第 " + (quizShown + 1) + " 题 · 已延长 " + extensionCount + "/4 次 · 答对继续");
        tvQuizStem.setText(qv.stem);
        quizOptions.removeAllViews();
        final String[] letters = {"A", "B", "C", "D"};
        for (int i = 0; i < qv.options.size(); i++) {
            final int idx = i;
            Button opt = ghostButton(letters[Math.min(i, 3)] + ". " + qv.options.get(i), C_TEXT);
            opt.setOnClickListener(v -> submitAnswer(idx));
            quizOptions.addView(margin(opt, 0, i == 0 ? 0 : 10, 0, 0));
        }
        tvQuizFeedback.setText("知识点：" + qv.knowledgePoint);
        tvQuizFeedback.setTextColor(C_SUB);
    }

    private void submitAnswer(int optionIndex) {
        boolean correct = BuiltinQuestionBank.isCorrect(currentQuestion, optionIndex);
        quizShown++;
        VerdictEngine.Verdict vd = VerdictEngine.judgeV2(
                currentQuestion.id, correct, wrongCount, currentQuestion.point, extensionCount);
        wrongCount = vd.wrongCount;
        if (correct) quizCorrect++;
        switch (vd.action) {
            case RESUME_WITH_EXTENSION:
                extensionCount = vd.extendGranted ? extensionCount + 1 : extensionCount;
                extensionSec += vd.extendSeconds;
                GuardStore.setExtCount(this, extensionCount);
                GuardStore.setExtSec(this, extensionSec);
                // 延长后恢复会话，重新计时
                GuardStore.setSessionActive(this, true);
                GuardStore.setDueLock(this, false);
                Toast.makeText(this, getString(R.string.answer_correct_extend, extensionCount, ExtensionEngine.MAX_EXTEND_COUNT),
                        Toast.LENGTH_SHORT).show();
                android.util.Log.i("KidGuard", "AUDIT EXTEND +" + vd.extendSeconds + "s count=" + extensionCount);
                transition(GuardState.COUNTDOWN, "ANSWER_CORRECT_EXTEND");
                break;
            case CAP_REACHED:
                transition(GuardState.PARENT_UNLOCK_REQUIRED, "CAP_REACHED");
                break;
            case STOP_USAGE:
                GuardStore.setSessionActive(this, false);
                android.util.Log.i("KidGuard", "AUDIT STOP_USAGE wrongCount=" + wrongCount);
                transition(GuardState.USAGE_STOPPED, "ANSWER_WRONG_STOP");
                break;
            default:
                transition(GuardState.COUNTDOWN, "ANSWER_FALLBACK");
        }
    }

    /** 答错停止后家长解锁：验证 PIN，追加解锁时长并恢复会话。 */
    private void onParentUnlockFromStop() {
        if (!PinGuard.verify(this, PinGuard.Kind.PARENT, etStopPin.getText().toString().trim())) {
            etStopPin.setError(PinGuard.isLocked(this) ? "已锁定，请稍后重试" : "PIN 错误"); return;
        }
        grantParentUnlock("PARENT_UNLOCK_FROM_STOP");
    }

    /** 满20分钟后家长解锁：验证 PIN，追加 15 分钟（不限次）并恢复会话。 */
    private void onParentUnlockFromCap() {
        if (!PinGuard.verify(this, PinGuard.Kind.PARENT, etUnlockPin.getText().toString().trim())) {
            etUnlockPin.setError(PinGuard.isLocked(this) ? "已锁定，请稍后重试" : "PIN 错误"); return;
        }
        grantParentUnlock("PARENT_UNLOCK_FROM_CAP");
    }

    private void grantParentUnlock(String reason) {
        long grant = GuardStore.getUnlockGrantSec(this);
        extensionSec += grant;
        GuardStore.setExtSec(this, extensionSec);
        GuardStore.setSessionActive(this, true);
        GuardStore.setDueLock(this, false);
        wrongCount = 0;
        android.util.Log.i("KidGuard", "AUDIT " + reason + " +" + grant + "s");
        Toast.makeText(this, getString(R.string.parent_unlock_grant), Toast.LENGTH_SHORT).show();
        transition(GuardState.COUNTDOWN, reason);
    }

    /** 日上限 PIN（兼容保留）。 */
    private void onDailyPin() {
        String pin = etPin.getText().toString().trim();
        if (!PinGuard.verify(this, PinGuard.Kind.PARENT, pin)) { etPin.setError("PIN 错误"); return; }
        long grant = GuardStore.getUnlockGrantSec(this);
        extensionSec += grant;
        GuardStore.setExtSec(this, extensionSec);
        GuardStore.setSessionActive(this, true);
        etPin.setText("");
        Toast.makeText(this, "已追加时长", Toast.LENGTH_SHORT).show();
        transition(GuardState.COUNTDOWN, "PARENT_PIN_EXTENSION");
    }

    /** 隐藏设置入口：先验证家长 PIN，再执行动作。 */
    private void askParentPinThen(String title, final Runnable action) {
        final EditText et = pinInput("家长 PIN");
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(et)
                .setPositiveButton("验证", (d, w) -> {
                    if (PinGuard.verify(this, PinGuard.Kind.PARENT, et.getText().toString().trim())) action.run();
                    else Toast.makeText(this, PinGuard.isLocked(this) ? "已锁定，请稍后重试" : "PIN 错误", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showParentSettings() {
        View v = getLayoutInflater().inflate(R.layout.dialog_parent, null);
        final EditText etWd = v.findViewById(R.id.et_weekday);
        final EditText etHol = v.findViewById(R.id.et_holiday);
        final EditText etStart = v.findViewById(R.id.et_curfew_start);
        final EditText etEnd = v.findViewById(R.id.et_curfew_end);
        final android.widget.CheckBox cbCurfew = v.findViewById(R.id.cb_curfew);
        final android.widget.CheckBox cbAutoTrack = v.findViewById(R.id.cb_auto_track);
        etWd.setText(String.valueOf(weekdayCap));
        etHol.setText(String.valueOf(holidayCap));
        etStart.setText(CurfewEngine.formatTime(curfewStartMin));
        etEnd.setText(CurfewEngine.formatTime(curfewEndMin));
        cbCurfew.setChecked(curfewEnabled);
        cbAutoTrack.setChecked(GuardStore.getAutoTrackEnabled(this));
        new AlertDialog.Builder(this)
                .setTitle("家长设置 · 日上限 / 最晚时间")
                .setView(v)
                .setPositiveButton("保存", (d, w) -> {
                    try {
                        int wd = Integer.parseInt(etWd.getText().toString().trim());
                        int hol = Integer.parseInt(etHol.getText().toString().trim());
                        if (wd <= 0 || hol <= 0) throw new NumberFormatException();
                        weekdayCap = wd; holidayCap = hol;
                        curfewEnabled = cbCurfew.isChecked();
                        String s = etStart.getText().toString().trim();
                        String e = etEnd.getText().toString().trim();
                        if (s.isEmpty()) s = "22:00";
                        if (e.isEmpty()) e = "06:00";
                        curfewStartMin = CurfewEngine.parseTime(s);
                        curfewEndMin = CurfewEngine.parseTime(e);
                        curfewBypass = false;
                        // v2.1：写入持久化 + 重排系统闹钟（杀进程/重启后设置与闹钟都保留）
                        GuardStore.setCurfewEnabled(this, curfewEnabled);
                        GuardStore.setCurfewStartMin(this, curfewStartMin);
                        GuardStore.setCurfewEndMin(this, curfewEndMin);
                        GuardStore.setCurfewArmed(this, false);
                        GuardStore.setCurfewBypassUntilMs(this, 0L);
                        // v2.2：自动计时开关（关闭则回退到手动"开始使用"模式）
                        GuardStore.setAutoTrackEnabled(this, cbAutoTrack.isChecked());
                        CurfewAlarm.scheduleNext(this);
                        applySessionParams();
                        updateStats();
                        Toast.makeText(this, "已保存设置（含宵禁闹钟/自动计时）", Toast.LENGTH_SHORT).show();
                    } catch (Exception ex) {
                        Toast.makeText(this, "输入无效：时间须为 HH:mm", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("更多防护", (d, w) -> showMoreProtectionMenu())
                .setNegativeButton("取消", null).show();
    }

    /** v2.4 更多防护入口：局域网家长端 / 防卸载与隐藏图标。 */
    private void showMoreProtectionMenu() {
        new AlertDialog.Builder(this)
                .setTitle("更多防护")
                .setItems(new CharSequence[]{"局域网家长端（同 WiFi 网页）", "防卸载与隐藏图标 (v2.4)"},
                        (d, which) -> {
                            if (which == 0) showWebParentSettings();
                            else showDeviceGuardSettings();
                        })
                .setNegativeButton("返回", null)
                .show();
    }

    /** v2.4 设备管理员激活 + 图标隐藏。均须家长确认，不静默执行。 */
    private void showDeviceGuardSettings() {
        android.app.admin.DevicePolicyManager dpm =
                (android.app.admin.DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
        android.content.ComponentName admin = new android.content.ComponentName(this,
                com.jay.kidguard.core.GuardDeviceAdmin.class);
        boolean adminActive = dpm != null && dpm.isAdminActive(admin);
        boolean hidden = IconHideController.isHidden(this);
        String entries = String.join("、",
                DeviceGuardPolicy.availableEntryLabels(hidden,
                        GuardStore.isWebEnabled(this), false));  // 暗码可用性无法探测，按不可用保守估算

        String msg = "【防卸载】" + (adminActive ? "已激活" : "未激活")
                + "\n激活后卸载需先取消管理员，多一道门槛；不能阻止强行停止。"
                + "\n\n【桌面图标】" + (hidden ? "已隐藏" : "显示中")
                + "\n当前恢复入口：" + entries
                + "\n\n注意：隐藏图标前须保证至少有一个服务停止时仍可用的入口。";
        new AlertDialog.Builder(this)
                .setTitle("常驻防护 (v2.4)")
                .setMessage(msg)
                .setPositiveButton(adminActive ? "取消设备管理员" : "激活设备管理员", (dd, ww) -> {
                    if (adminActive) {
                        dpm.removeActiveAdmin(admin);
                        Toast.makeText(this, "已取消设备管理员，现在可以被卸载", Toast.LENGTH_SHORT).show();
                    } else {
                        Intent intent = new Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                        intent.putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin);
                        intent.putExtra(android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                                "激活后卸载到点啦需先取消管理员，保护儿童守护不被绕过。");
                        startActivity(intent);
                    }
                })
                .setNeutralButton(hidden ? "恢复图标" : "隐藏图标", (dd, ww) -> {
                    if (hidden) {
                        IconHideController.setHidden(this, false);
                        Toast.makeText(this, "图标已恢复", Toast.LENGTH_SHORT).show();
                    } else {
                        boolean web = GuardStore.isWebEnabled(this);
                        if (!DeviceGuardPolicy.canHideIcon(web, false)) {
                            Toast.makeText(this, DeviceGuardPolicy.hideIconWarning(false, false),
                                    Toast.LENGTH_LONG).show();
                        } else {
                            IconHideController.setHidden(this, true);
                            Toast.makeText(this, DeviceGuardPolicy.hideIconWarning(true, false),
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNegativeButton("返回", null)
                .show();
    }

    /** v2.3 局域网家长端开关：默认关闭，仅同 WiFi 可达，URL 带随机 token。 */
    private void showWebParentSettings() {
        boolean enabled = GuardStore.isWebEnabled(this);
        ParentWebServer srv = new ParentWebServer(this);
        String token = srv.ensureToken();
        String url = "http://" + srv.localIp() + ":" + ParentWebServer.PORT + "/status?token=" + token;
        String msg = (enabled ? "【当前：已开启】" : "【当前：关闭】")
                + "\n\n访问地址（仅同一 WiFi 可用）：\n" + url
                + "\n\n敏感操作（解锁/结束计时/改规则）需再输入家长 PIN。"
                + "\n开启后请确认手机未连公共 WiFi，避免他人同网段访问。";
        new AlertDialog.Builder(this)
                .setTitle("局域网家长端")
                .setMessage(msg)
                .setPositiveButton(enabled ? "关闭" : "开启", (d, w) -> {
                    boolean next = !enabled;
                    GuardStore.setWebEnabled(this, next);
                    if (next) {
                        if (parentWebServer == null) parentWebServer = new ParentWebServer(this);
                        parentWebServer.start();
                        Toast.makeText(this, "局域网家长端已开启", Toast.LENGTH_SHORT).show();
                    } else {
                        if (parentWebServer != null) { parentWebServer.stop(); parentWebServer = null; }
                        Toast.makeText(this, "局域网家长端已关闭", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("重置 token", (d, w) -> {
                    GuardStore.setWebToken(this, "");
                    Toast.makeText(this, "token 已重置，下次开启生效", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("返回", null)
                .show();
    }

    // ================= 辅助显示 =================
    private void updateClock(long capSec) {
        long remain = capSec - dailyUsedSec;
        tvClock.setText(fmtMs(Math.max(0, remain) * 1000L));
        tvStats.setText((demoMode ? "演示模式 · " : "") + "距到点还有");
    }

    private void updateStats() {
        long capSec = GuardStore.getCapSec(this) == 0 ? (long)(holiday?holidayCap:weekdayCap)*60L : GuardStore.getCapSec(this);
        String type = holiday ? "节假日" : "工作日";
        String stat = "今日已用 " + (dailyUsedSec / 60) + "/" + (capSec/60) + " 分钟（" + type + "）"
                + " · 已延长 " + extensionCount + "/4 次"
                + "\n最晚时间 " + CurfewEngine.formatTime(curfewStartMin)
                + (curfewEnabled ? "（宵禁开启）" : "（宵禁关闭）")
                + "\n" + (GuardStore.getAutoTrackEnabled(this)
                    ? "解锁自动计时 · 灭屏暂停" : "手动计时模式（需点开始使用）");
        tvStats.setText(stat);
        if (state == GuardState.IDLE || state == GuardState.SESSION_END) {
            tvClock.setText((dailyUsedSec / 60) + "′");
        }
    }

    private boolean isWeekend() {
        int dow = new Date().getDay();
        return dow == 0 || dow == 6;
    }

    private static String fmtMs(long ms) {
        if (ms < 0) ms = 0;
        long totalSec = ms / 1000;
        return String.format(Locale.CHINA, "%02d:%02d", totalSec / 60, totalSec % 60);
    }

    // ================= 视觉工厂 =================
    private TextView text(String s, int sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s); tv.setTextSize(sp); tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private Button button(String label, int bg) {
        Button b = new Button(this);
        b.setText(label); b.setAllCaps(false); b.setTextColor(C_CARD);
        b.setTextSize(15); b.setMinHeight(dp(48));
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        b.setBackground(gradient(bg));
        return b;
    }

    private Button ghostButton(String label, int color) {
        Button b = new Button(this);
        b.setText(label); b.setAllCaps(false); b.setTextColor(color);
        b.setTextSize(14); b.setMinHeight(dp(46));
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(C_CARD); gd.setCornerRadius(dp(12)); gd.setStroke(dp(1), color);
        b.setBackground(gd);
        return b;
    }

    private LinearLayout card(int padDp) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(C_CARD); gd.setCornerRadius(dp(16)); gd.setStroke(dp(1), C_DIVIDER);
        c.setBackground(gd);
        c.setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp));
        return c;
    }

    private TextView badge(String label, int color) {
        TextView tv = text(label, 12, C_CARD, true);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color); gd.setCornerRadius(dp(40));
        tv.setBackground(gd);
        tv.setPadding(dp(14), dp(5), dp(14), dp(5));
        return tv;
    }

    private EditText pinInput(String hint) {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setTransformationMethod(new android.text.method.PasswordTransformationMethod());
        et.setHint(hint); et.setGravity(Gravity.CENTER); et.setTextSize(20);
        et.setTextColor(C_TEXT); et.setHintTextColor(C_SUB);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(C_CARD); gd.setCornerRadius(dp(12)); gd.setStroke(dp(1), C_DIVIDER);
        et.setBackground(gd);
        et.setPadding(dp(12), dp(14), dp(12), dp(14));
        return et;
    }

    private GradientDrawable gradient(int color) {
        GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{lighten(color, 0.12f), color});
        gd.setCornerRadius(dp(12));
        return gd;
    }

    private GradientDrawable circle(int color, int sizeDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL); gd.setColor(color);
        return gd;
    }

    private int lighten(int color, float f) {
        int r = Math.round(Color.red(color) + (255 - Color.red(color)) * f);
        int g = Math.round(Color.green(color) + (255 - Color.green(color)) * f);
        int b = Math.round(Color.blue(color) + (255 - Color.blue(color)) * f);
        return Color.rgb(r, g, b);
    }

    private View centered(View v, int wDp, int hDp) {
        int w = wDp < 0 ? -1 : dp(wDp);
        int h = hDp < 0 ? -2 : dp(hDp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        v.setLayoutParams(lp);
        return v;
    }

    private View margin(View v, int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(l), dp(t), dp(r), dp(b));
        v.setLayoutParams(lp);
        return v;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
