package com.kmika.tvquiz.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本机配置 + 家长统计。走 SharedPreferences 即可（配置丢一次不影响核心逻辑）。
 */
object Settings {

    const val SUBJECT_CHINESE = "chinese"
    const val SUBJECT_MATH = "math"
    const val SUBJECT_ENGLISH = "english"
    // 初中新增学科（题库来源 taxonomy，见 docs/06-初中题库来源与融合报告.md）
    const val SUBJECT_PHYSICS = "physics"
    const val SUBJECT_CHEMISTRY = "chemistry"
    const val SUBJECT_BIOLOGY = "biology"
    const val SUBJECT_HISTORY = "history"
    const val SUBJECT_GEOGRAPHY = "geography"
    const val SUBJECT_POLITICS = "politics"

    val ALL_SUBJECTS = listOf(
        SUBJECT_CHINESE, SUBJECT_MATH, SUBJECT_ENGLISH,
        SUBJECT_PHYSICS, SUBJECT_CHEMISTRY, SUBJECT_BIOLOGY,
        SUBJECT_HISTORY, SUBJECT_GEOGRAPHY, SUBJECT_POLITICS
    )

    /** 小学 1~6 + 初中 7~9（7=初一/七年级，8=初二，9=初三） */
    val ALL_GRADES = (1..9).toList()

    private val GRADE_NAMES = arrayOf(
        "一年级", "二年级", "三年级", "四年级", "五年级", "六年级",
        "七年级", "八年级", "九年级"
    )

    /** 是否初中年级（决定跨年级兜底不跨学段） */
    fun isJuniorGrade(grade: Int): Boolean = grade in 7..9

    /** 答题流水最多留多少条（够家长回看近况即可，不做无限增长） */
    private const val ANSWER_LOG_MAX = 30
    private const val KEY_ANSWER_LOG = "answer_log"

    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.applicationContext.getSharedPreferences("tvquiz_settings", Context.MODE_PRIVATE)
        if (!sp.getBoolean("inited", false)) {
            sp.edit().putBoolean("inited", true).apply()
        }
    }

    // ---------------- 守护开关 ----------------

    var enabled: Boolean
        get() = sp.getBoolean("enabled", true)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    /**
     * 锁 HOME（设备所有者 + Lock Task）总开关，默认关。
     *
     * 1.0.24 真机反馈：设备所有者上锁后答题页按 OK 无反应（怀疑锁态下窗口失焦、
     * 按键落到 systemui）。默认关 = 退回 1.0.23 的「后台拉回」链路，保证答题不被锁死；
     * 只有在真机上验证过 OK 可用的设备，才由家长手动打开。
     */
    var kioskEnabled: Boolean
        get() = sp.getBoolean("kiosk_enabled", false)
        set(v) = sp.edit().putBoolean("kiosk_enabled", v).apply()

    /**
     * 是否记录运行日志（默认关）。
     *
     * 真机排查才需要，平时关着不写文件，避免 128KB 环形日志长期占电视存储。
     */
    var runLogEnabled: Boolean
        get() = sp.getBoolean("run_log_enabled", false)
        set(v) = sp.edit().putBoolean("run_log_enabled", v).apply()

    /**
     * 守护服务是否完成过「首次初始化」（即至少成功启动并运行过一次）。
     *
     * 只用于 1.0.10 的闹钟自愈判断：家长装完包、守护还没真正跑起来之前，
     * 不该因为服务被系统回收反而被闹钟拉起来。
     */
    var guardInited: Boolean
        get() = sp.getBoolean("guard_inited", false)
        set(v) = sp.edit().putBoolean("guard_inited", v).apply()

    /** 弹窗间隔（毫秒），默认 10 分钟 */
    var intervalMs: Long
        get() = sp.getLong("interval_ms", 10 * 60 * 1000L)
        set(v) = sp.edit().putLong("interval_ms", v).apply()

    /**
     * 当前生效的弹窗间隔（毫秒）。
     *
     * 直接取家长设置的间隔；「按 10 秒弹」这类秒级间隔就是普通间隔里的一个选项，
     * 不再有独立的测试模式分支。
     */
    fun activeIntervalMs(): Long = intervalMs

    /**
     * 是否隐藏桌面图标（防卸载档位 1）。1.0.18 起功能已移除，字段仅用于升级时清理历史值。
     *
     * 只记录家长意愿，真实状态由 [IconHider] 落到 activity-alias 的组件状态上，
     * 进程启动时 IconHider.sync 会做一次校准。
     */
    var iconHidden: Boolean
        get() = sp.getBoolean("icon_hidden", false)
        set(v) = sp.edit().putBoolean("icon_hidden", v).apply()

    /**
     * 弹窗后多久无操作自动换题（毫秒）。
     *
     * 默认 0 = 关闭：不答题就一直停在当前这道题，不换题、不消失。
     * 只有显式设成正数时才启用「无操作换题」。
     */
    var pendingIdleTimeoutMs: Long
        get() = sp.getLong("pending_idle_timeout_ms", 0L)
        set(v) = sp.edit().putLong("pending_idle_timeout_ms", v).apply()

    /** 无操作换题的分钟数，用于提示文案 */
    fun pendingIdleTimeoutMinutes(): Int = (pendingIdleTimeoutMs / 60000L).toInt().coerceAtLeast(1)

    // ---------------- 出题策略 ----------------

    /**
     * 家长选定的出题年级上限（1~6）。
     *
     * 与 [minGrade] 组成闭区间范围一起决定抽题池：如「2~4 年级」只出 2、3、4 年级的题。
     */
    var mainGrade: Int
        get() = sp.getInt("main_grade", 6).let { if (it in ALL_GRADES) it else 6 }
        set(v) = sp.edit().putInt("main_grade", if (v in ALL_GRADES) v else 6).apply()

    /**
     * 出题年级下限（1~6），默认 1。
     *
     * 读取时永远夹在 1..[mainGrade] 之间：即使偏好里残留了「下限大于上限」的脏数据，
     * 也不会出现空区间导致一道题都抽不出来。
     */
    var minGrade: Int
        get() = sp.getInt("min_grade", 1).coerceIn(1, mainGrade)
        set(v) {
            val up = mainGrade
            sp.edit().putInt("min_grade", v.coerceIn(1, up)).apply()
        }

    /** 设置年级区间（自动收敛，保证 lower <= upper） */
    fun setGradeRange(lower: Int, upper: Int) {
        val up = upper.coerceIn(ALL_GRADES.first(), ALL_GRADES.last())
        val low = lower.coerceIn(ALL_GRADES.first(), up)
        sp.edit().putInt("main_grade", up).putInt("min_grade", low).apply()
    }

    fun gradeName(grade: Int = mainGrade): String =
        GRADE_NAMES.getOrNull(grade - 1) ?: GRADE_NAMES.last()

    /** 年级区间文案：二年级~四年级 / 三年级 */
    fun gradeRangeName(): String {
        val low = minGrade
        val up = mainGrade
        return if (low >= up) gradeName(low) else "${gradeName(low)}~${gradeName(up)}"
    }

    // ---------------- 学霸模式 ----------------

    /**
     * 学霸模式：开启后不按间隔弹题，而是一直连续答题。
     *
     * 答对不关窗、立刻换下一题；答题界面右下角有「退出学霸模式」按钮（需家长 PIN），
     * 退出后回到常规守护模式（按间隔弹题）。
     */
    var studyMode: Boolean
        get() = sp.getBoolean("study_mode", false)
        set(v) = sp.edit().putBoolean("study_mode", v).apply()

    fun isSubjectEnabled(subject: String): Boolean =
        sp.getBoolean("subject_$subject", true)

    fun setSubjectEnabled(subject: String, on: Boolean) =
        sp.edit().putBoolean("subject_$subject", on).apply()

    fun enabledSubjects(): List<String> = ALL_SUBJECTS.filter { isSubjectEnabled(it) }

    // ---------------- 提示语 ----------------

    var tipTitle: String
        get() = sp.getString("tip_title", "") ?: ""
        set(v) = sp.edit().putString("tip_title", v).apply()

    // ---------------- 家长 PIN ----------------

    var pin: String
        get() = sp.getString("pin", "0000") ?: "0000"
        set(v) = sp.edit().putString("pin", v).apply()

    // ---------------- 远程题库 ----------------

    /**
     * 远程题库清单地址（Gitee 仓库，和 APK 更新同一个仓库）。
     *
     * 清单里写 version / questionsUrl / md5，客户端按相对路径解析题目文件。
     * 家长在设置页点「更新题库」会无视 12 小时节流，强制拉一次。
     */
    var remoteUrl: String
        get() = sp.getString(
            "remote_url",
            // 到点啦·TV版：默认关闭远程题库，避免上游 Gitee 题库覆盖融合的 18008 题（含自建初中题）。
            // 家长如自有题库服务，可在设置页手动填入清单 URL。
            ""
        ) ?: ""
        set(v) = sp.edit().putString("remote_url", v).apply()

    var remoteVersion: Int
        get() = sp.getInt("remote_version", 0)
        set(v) = sp.edit().putInt("remote_version", v).apply()

    /** 当前生效题库的版本号（来自题库 JSON 的 version 字段，内置或远程都可能） */
    var localBankVersion: Int
        get() = sp.getInt("local_bank_version", 0)
        set(v) = sp.edit().putInt("local_bank_version", v).apply()

    /** 当前题库来源：remote=远程热更题库，builtin=APK 内置题库 */
    var bankSource: String
        get() = sp.getString("bank_source", "builtin") ?: "builtin"
        set(v) = sp.edit().putString("bank_source", v).apply()

    /** 最近一次「更新题库」的结果文案，设置页直接展示 */
    var lastBankUpdateText: String
        get() = sp.getString("last_bank_update_text", "") ?: ""
        set(v) = sp.edit().putString("last_bank_update_text", v).apply()

    var lastUpdateCheck: Long
        get() = sp.getLong("last_update_check", 0L)
        set(v) = sp.edit().putLong("last_update_check", v).apply()

    // ---------------- App 自更新（Gitee 分发） ----------------

    /** 上次检查 APK 新版本的时间戳 */
    var updateLastCheck: Long
        get() = sp.getLong("apk_update_check", 0L)
        set(v) = sp.edit().putLong("apk_update_check", v).apply()

    /** 启动时是否静默检查 APK 新版本 */
    var updateAutoCheck: Boolean
        // 到点啦·TV版：默认关闭自动更新检查，避免把品牌版自动替换回上游「电视小卫士」。
        get() = sp.getBoolean("apk_update_auto", false)
        set(v) = sp.edit().putBoolean("apk_update_auto", v).apply()

    // ---------------- 统计 ----------------

    fun recordPopup() = bump("stat_popups")

    fun recordCorrect(grade: Int) {
        bump("stat_correct")
        bump("stat_correct_g$grade")
    }

    fun recordWrong(grade: Int) {
        bump("stat_wrong")
        bump("stat_wrong_g$grade")
    }

    fun recordUnlock() = bump("stat_unlock")

    /**
     * 清零「答对 X · 答错 Y」计数（家长设置页入口）。
     *
     * 只清总数与分级计数，不动答题流水（答题记录页仍可回溯历史）。
     * 用 commit 而非 apply：家长点完立刻返回答题页时，提示卡读到的必须是 0。
     */
    fun clearQuizStats() {
        val editor = sp.edit()
        sp.all.keys.filter { it.startsWith("stat_correct") || it.startsWith("stat_wrong") }
            .forEach { editor.remove(it) }
        editor.commit()
    }

    /** 无操作超时换题次数 */
    fun recordIdleSwap() = bump("stat_idle_swap")

    fun recordPowerCut() = bump("stat_powercut")

    fun recordRebootRecover() = bump("stat_reboot_recover")

    // ---------------- 答题流水（最近若干条，供设置页「答题记录」页展示） ----------------

    /** 一条答题流水 */
    data class AnswerLogEntry(
        val time: Long,
        val subject: String,
        val grade: Int,
        val correct: Boolean
    )

    fun recordAnswer(subject: String, grade: Int, correct: Boolean) {
        val old = runCatching { JSONArray(sp.getString(KEY_ANSWER_LOG, "[]")) }
            .getOrElse { JSONArray() }
        val fresh = JSONArray()
        fresh.put(
            JSONObject().apply {
                put("t", System.currentTimeMillis())
                put("s", subject)
                put("g", grade)
                put("c", correct)
            }
        )
        val keep = minOf(old.length(), ANSWER_LOG_MAX - 1)
        for (i in 0 until keep) {
            old.optJSONObject(i)?.let { fresh.put(it) }
        }
        sp.edit().putString(KEY_ANSWER_LOG, fresh.toString()).apply()
    }

    /** 最近答题流水，越新的越靠前 */
    fun recentAnswers(max: Int = 15): List<AnswerLogEntry> {
        val arr = runCatching { JSONArray(sp.getString(KEY_ANSWER_LOG, "[]")) }
            .getOrElse { JSONArray() }
        val out = ArrayList<AnswerLogEntry>(minOf(max, arr.length()))
        for (i in 0 until arr.length()) {
            if (out.size >= max) break
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                AnswerLogEntry(
                    time = o.optLong("t", 0L),
                    subject = o.optString("s", ""),
                    grade = o.optInt("g", 0),
                    correct = o.optBoolean("c", false)
                )
            )
        }
        return out
    }

    fun clearAnswerLog() {
        sp.edit().remove(KEY_ANSWER_LOG).apply()
    }

    fun stat(key: String): Int = sp.getInt(key, 0)

    fun correctRate(): Int {
        val c = stat("stat_correct")
        val w = stat("stat_wrong")
        val total = c + w
        return if (total == 0) 0 else (c * 100 / total)
    }

    fun gradeCorrectRate(grade: Int): Int {
        val c = stat("stat_correct_g$grade")
        val w = stat("stat_wrong_g$grade")
        val total = c + w
        return if (total == 0) -1 else (c * 100 / total)
    }

    private fun bump(key: String) {
        sp.edit().putInt(key, sp.getInt(key, 0) + 1).apply()
    }

    // ------------------------------------------------------------ 开机自启可观测
    //
    // 电视重启后守护没起来，只有两种可能：
    // ① ROM 根本没把开机广播派给本应用（国产电视常见：自启动白名单默认关闭）；
    // ② 广播收到了，但应用自己没把服务拉起来。
    // 这两个字段就是用来区分的：只要「收到时间」有值，就说明链路 ① 通着，
    // 问题在应用侧；一直是 0 则是 ROM 侧拦截，需要家长去系统设置里放开自启动。

    /** 最后一次收到自启类广播的时间戳（毫秒，0 表示装机以来从未收到） */
    var lastBootBroadcastAt: Long
        get() = sp.getLong(KEY_BOOT_RX_AT, 0L)
        private set(v) {
            sp.edit().putLong(KEY_BOOT_RX_AT, v).apply()
        }

    /** 最后一次收到的自启类广播 action */
    var lastBootBroadcastAction: String
        get() = sp.getString(KEY_BOOT_RX_ACTION, "") ?: ""
        private set(v) {
            sp.edit().putString(KEY_BOOT_RX_ACTION, v).apply()
        }

    /** 该广播里服务是否成功拉起；false 说明广播收到了但 startService 失败 */
    var lastBootLaunchOk: Boolean
        get() = sp.getBoolean(KEY_BOOT_LAUNCH_OK, false)
        private set(v) {
            sp.edit().putBoolean(KEY_BOOT_LAUNCH_OK, v).apply()
        }

    /** 累计收到的自启广播次数：用来判断「一次都没派发」还是「派发过但后来失灵」 */
    var bootBroadcastCount: Int
        get() = sp.getInt(KEY_BOOT_RX_COUNT, 0)
        private set(v) {
            sp.edit().putInt(KEY_BOOT_RX_COUNT, v).apply()
        }

    /** BootReceiver 收到自启广播后记账（在 goAsync 的后台线程里调用，不占广播窗口） */
    fun recordBootBroadcast(action: String, launchOk: Boolean) {
        val now = System.currentTimeMillis()
        sp.edit()
            .putLong(KEY_BOOT_RX_AT, now)
            .putString(KEY_BOOT_RX_ACTION, action)
            .putBoolean(KEY_BOOT_LAUNCH_OK, launchOk)
            .putInt(KEY_BOOT_RX_COUNT, sp.getInt(KEY_BOOT_RX_COUNT, 0) + 1)
            .apply()
    }

    /** 是否已经收到过自启广播 */
    fun hasBootBroadcast(): Boolean = lastBootBroadcastAt > 0L

    private const val KEY_BOOT_RX_AT = "boot_rx_at"
    private const val KEY_BOOT_RX_ACTION = "boot_rx_action"
    private const val KEY_BOOT_LAUNCH_OK = "boot_launch_ok"
    private const val KEY_BOOT_RX_COUNT = "boot_rx_count"
}
