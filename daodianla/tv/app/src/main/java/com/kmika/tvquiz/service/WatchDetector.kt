package com.kmika.tvquiz.service

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 观看判定。
 *
 * 目标场景是「孩子在看电视/视频才算观看时长」，因此不能简单用屏幕点亮计时。
 * 优先用 UsageStats 取前台应用，配合黑名单 + 音频活性判断；
 * 拿不到权限时退化为「屏幕亮 + 有音频输出」。
 *
 * 电视上的两个坑（真机排查结论）：
 * 1. 视频长播时 UsageStats 不再产生 MOVE_TO_FOREGROUND 事件，只看最近两分钟的事件
 *    会「什么都查不到」，从而永远判不出在看电视、永远不累计。这里改为：拉长回看窗口 +
 *    进程内缓存上次前台包 + queryUsageStats 兜底。
 * 2. 用 HDMI / 原生电视输入时，前台包是电视播放器而 isInteractive 可能是 false，
 *    不能用「屏幕是否交互」当作观看的前提，只有「判定不出前台」时才退化为声音/亮屏兜底。
 */
class WatchDetector(private val ctx: Context) {

    companion object {
        private const val TAG = "WatchDetector"

        /** 回看多久的 UsageEvents 去「最近一次回到前台」（视频长播时事件会很稀疏） */
        private const val EVENT_WINDOW_MS = 15 * 60 * 1000L

        /** 前台包名缓存有效期：长时间看同一个应用靠缓存续命 */
        private const val FOREGROUND_CACHE_MS = 30 * 60 * 1000L

        /** queryUsageStats 兜底结果的可信时间窗，太久以前用过的包不算当前前台 */
        private const val LAST_USED_TRUST_MS = 30 * 60 * 1000L

        /** 使用情况权限检查缓存，避免每秒 tick 都去问 AppOps */
        private const val ACCESS_CHECK_MS = 60 * 1000L

        /** 后台前台取证的采样周期：2 秒一次，足够跟上换应用的节奏，又不会把低端芯片压满 */
        private const val SAMPLE_INTERVAL_MS = 2000L

        /** 不用计时的前台包名（系统界面类） */
        private val SYSTEM_UI_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.settings",
            "com.android.tv.settings",
            "com.xiaomi.mitv.settings",
            "com.mitv.settings"
        )
    }

    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val pm = ctx.packageManager
    private val power = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager

    @Suppress("DEPRECATION")
    private val usm: UsageStatsManager? =
        ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager

    /** 本应用自己的包名 */
    private val self = ctx.packageName

    // ---------------- 进程内缓存 ----------------

    // 缓存现在由后台采样线程写、主线程读，必须 volatile 保证可见性
    @Volatile
    private var cachedForeground: String? = null

    @Volatile
    private var cachedForegroundAt = 0L

    @Volatile
    private var accessCached: Boolean = false

    @Volatile
    private var accessCachedAt = 0L

    /** 最近一次判定的说明，给设置页/日志排查用 */
    @Volatile
    var lastDecision: String = "尚未判定"
        private set

    // ---------------- 后台采样快照 ----------------
    //
    // 为什么要有这一层：queryEvents(15 分钟窗口) + queryUsageStats 在 Amlogic S905 这类
    // 老电视芯片上单次要几十到几百毫秒。守护每秒 tick 里原本要同步查 2~3 次（isWatching
    // 一次、日志参数 statusLabel 又一次、pending 分支 isHomeForeground 再一次），主线程被
    // 反复占住，tick 的实际周期被拉到 1.2~2 秒，累计值就比墙钟慢，表现为「到点了却晚弹」。
    //
    // 现在改成：后台线程每 2 秒取证一次写快照，主线程（tick / 设置页）只读快照，零阻塞。

    @Volatile
    private var snapPkg: String? = null

    @Volatile
    private var snapValid: Boolean = false

    // 原始前台（不过滤系统设置/自家包）+ 最近一次前台 Activity 类名。
    //
    // 为什么单独留一份：snapPkg 走的是 isNoisePackage 过滤，系统设置包会被当成噪声丢掉，
    // 而「孩子进系统设置要弹题」「家长跳设备管理员授权页要放行」恰恰都要看到设置包。
    @Volatile
    private var snapRawPkg: String? = null

    @Volatile
    private var snapRawClass: String? = null

    private val sampler: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "watch-detector-sampler").apply { isDaemon = true }
        }
    }

    private var sampleFuture: ScheduledFuture<*>? = null

    /** 开始后台采样（GuardService.onCreate 调）；首次同步取一次，避免刚起来的两秒判成「未知」 */
    fun startSampling() {
        if (sampleFuture != null) return
        refreshSnapshot()
        sampleFuture = try {
            sampler.scheduleWithFixedDelay(
                { refreshSnapshot() },
                SAMPLE_INTERVAL_MS,
                SAMPLE_INTERVAL_MS,
                TimeUnit.MILLISECONDS
            )
        } catch (t: Throwable) {
            Log.w(TAG, "启动前台采样失败: ${t.message}")
            null
        }
    }

    /** 停止后台采样（GuardService.onDestroy 调） */
    fun stopSampling() {
        try {
            sampleFuture?.cancel(false)
        } catch (t: Throwable) {
        }
        sampleFuture = null
    }

    /** 后台线程里跑：真正去 UsageStats 取证，结果写快照 */
    private fun refreshSnapshot() {
        try {
            val raw = resolveRawForeground()
            snapRawPkg = raw?.first
            snapRawClass = raw?.second
            val pkg = resolveForeground()
            snapPkg = pkg
            snapValid = true
        } catch (t: Throwable) {
            Log.d(TAG, "前台采样失败: ${t.message}")
        }
    }

    /** 立刻在后台补一次取证（收答题窗后调用，不阻塞调用方） */
    private fun refreshSnapshotAsync() {
        try {
            sampler.execute { refreshSnapshot() }
        } catch (t: Throwable) {
            snapPkg = null
        }
    }

    /** 快照里的前台包名（不触发任何查询，主线程可安全调用） */
    fun snapshotPackage(): String? = if (snapValid) snapPkg else null

    /**
     * 快照里的「原始」前台包名：不做 isNoisePackage 过滤，系统设置包 / 自家包都会返回。
     *
     * 给系统设置拦截判定用 —— 过滤后的 [snapshotPackage] 看不到设置包。
     */
    fun rawForegroundPackage(): String? = if (snapValid) snapRawPkg else null

    /** 快照里最近一次前台 Activity 的类名（可能为 null，仅给设备管理员授权页白名单用） */
    fun rawForegroundClass(): String? = if (snapValid) snapRawClass else null

    fun isSnapshotReady(): Boolean = snapValid

    fun isScreenOn(): Boolean = power.isInteractive

    /** 是否有「使用情况访问」权限（结果缓存 1 分钟） */
    fun hasUsageAccess(): Boolean {
        val now = System.currentTimeMillis()
        if (accessCachedAt > 0 && now - accessCachedAt < ACCESS_CHECK_MS) return accessCached
        val result = try {
            val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    self
                )
            } else {
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    self
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (t: Throwable) {
            Log.d(TAG, "usage access 检测失败: ${t.message}")
            false
        }
        accessCached = result
        accessCachedAt = now
        return result
    }

    /**
     * 取最近一次回到前台的应用包名（**只返回「真实内容应用」**，主线程安全）。
     *
     * 关键约束：自家包（答题窗/做题页所在的 tvquiz）永远不作为前台结果返回。
     * 原因：真机实测「答对一次后再也不弹」就是被自家包污染——答题窗关闭后，
     * UsageEvents 里最新一条 MOVE_TO_FOREGROUND 可能仍是自家 Activity，而底下视频长播
     * 又不再产生新事件，于是每轮都拿到 self → 判成「自家界面，不计时」，再叠上 30 分钟
     * 缓存，表现就是永不弹题。这层过滤在 [resolveForeground] 里做。
     *
     * 本方法只读后台采样快照，不触发任何查询；快照未就绪时返回 null。
     */
    fun foregroundPackage(): String? = if (snapValid) snapPkg else null

    /**
     * 真正去 UsageStats 取证（**阻塞**，只允许后台采样线程调用）。
     *
     * 三级取证，任一级命中即返回：
     * 1. queryEvents 最近 [EVENT_WINDOW_MS] 内最近的非自家、非系统界面 MOVE_TO_FOREGROUND；
     * 2. queryUsageStats 里 lastTimeUsed 最大且足够新的非自家包；
     * 3. 进程内缓存的上次结果（视频长播时前两级都可能空）。
     */
    private fun resolveForeground(): String? {
        val manager = usm ?: return cachedForegroundOrNull()
        if (!hasUsageAccess()) return cachedForegroundOrNull()

        val now = System.currentTimeMillis()

        val fromEvents = latestFromEvents(manager, now)
        if (fromEvents != null) {
            rememberForeground(fromEvents, now)
            return fromEvents
        }

        val fromStats = latestFromStats(manager, now)
        if (fromStats != null) {
            rememberForeground(fromStats, now)
            return fromStats
        }

        return cachedForegroundOrNull()
    }

    /** 丢弃前台缓存：答题窗收起后强制下一次重新取证，避免自家包被缓存 30 分钟 */
    fun invalidateForeground() {
        cachedForeground = null
        cachedForegroundAt = 0L
        // 快照先作废，避免收窗后主线程继续读到答题窗期间的自家包判定；随后后台立刻补一次
        snapPkg = null
        snapValid = false
        snapRawPkg = null
        snapRawClass = null
        lastDecision = "刚收答题窗，重新取证"
        refreshSnapshotAsync()
    }

    /** 该包名是否不该作为「孩子在看的应用」 */
    private fun isNoisePackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return true
        return pkg == self || pkg in SYSTEM_UI_PACKAGES
    }

    /**
     * 原始前台取证：不过滤任何包，取窗口内时间戳最大的一条前台切换事件。
     *
     * 返回 (包名, Activity 类名)。类名可能为 null（部分 ROM 不填），调用方自行兜底。
     * 只在后台采样线程调用，和 [resolveForeground] 一样是阻塞查询。
     */
    private fun resolveRawForeground(): Pair<String, String?>? {
        val manager = usm ?: return null
        if (!hasUsageAccess()) return null
        return try {
            val now = System.currentTimeMillis()
            val events = manager.queryEvents(now - EVENT_WINDOW_MS, now) ?: return null
            val e = UsageEvents.Event()
            var bestPkg: String? = null
            var bestCls: String? = null
            var bestTs = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType != UsageEvents.Event.MOVE_TO_FOREGROUND) continue
                if (e.timeStamp < bestTs) continue
                val pkg = e.packageName ?: continue
                bestPkg = pkg
                bestTs = e.timeStamp
                bestCls = try {
                    e.className
                } catch (t: Throwable) {
                    null
                }
            }
            if (bestPkg == null) null else bestPkg to bestCls
        } catch (t: Throwable) {
            Log.d(TAG, "原始前台取证失败: ${t.message}")
            null
        }
    }

    private fun latestFromEvents(manager: UsageStatsManager, now: Long): String? {
        return try {
            val events = manager.queryEvents(now - EVENT_WINDOW_MS, now) ?: return null
            val e = UsageEvents.Event()
            var lastPkg: String? = null
            var lastTs = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND && e.timeStamp >= lastTs) {
                    val pkg = e.packageName
                    // 自家包/系统界面直接跳过，继续往前找真正的内容应用
                    if (!isNoisePackage(pkg)) {
                        lastPkg = pkg
                        lastTs = e.timeStamp
                    }
                }
            }
            lastPkg
        } catch (t: Throwable) {
            Log.d(TAG, "queryEvents 失败: ${t.message}")
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun latestFromStats(manager: UsageStatsManager, now: Long): String? {
        return try {
            val stats = manager.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY,
                now - 24 * 60 * 60 * 1000L,
                now
            ) ?: return null
            var bestPkg: String? = null
            var bestTs = 0L
            stats.forEach { s ->
                // 自家包会随着弹窗/答题页不断刷新 lastTimeUsed，必须排除，否则永远判成「自家界面」
                if (!isNoisePackage(s.packageName) && s.lastTimeUsed > bestTs) {
                    bestTs = s.lastTimeUsed
                    bestPkg = s.packageName
                }
            }
            // 太久以前用过的包不能当作「此刻在看」
            if (bestPkg != null && now - bestTs <= LAST_USED_TRUST_MS) bestPkg else null
        } catch (t: Throwable) {
            Log.d(TAG, "queryUsageStats 失败: ${t.message}")
            null
        }
    }

    private fun rememberForeground(pkg: String, now: Long) {
        if (isNoisePackage(pkg)) return
        cachedForeground = pkg
        cachedForegroundAt = now
    }

    private fun cachedForegroundOrNull(): String? {
        val pkg = cachedForeground ?: return null
        if (isNoisePackage(pkg)) return null
        val age = System.currentTimeMillis() - cachedForegroundAt
        return if (age in 0..FOREGROUND_CACHE_MS) pkg else null
    }

    /** 孩子按 HOME 逃到桌面了吗（答题期间需要把题重新顶回前台） */
    fun isHomeForeground(): Boolean {
        val pkg = foregroundPackage() ?: return false
        return isLauncher(pkg)
    }

    /** 当前前台是不是桌面（桌面不算观看） */
    private fun isLauncher(pkg: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            resolved?.activityInfo?.packageName == pkg
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * 当前是否在「看电视」——只有真的在看外部内容才算观看时长。
     *
     * 判定顺序：
     * 1. 能拿到前台包名时以它为准：自家界面/系统设置页不计时；停在桌面且亮屏也算观看
     *    （家长要求桌面也弹，避免孩子躲到桌面就不计时）；其他应用一律算在看
     *    （这里刻意不看 isInteractive：TV 用 HDMI/电视输入时可能判成非交互，看的是内容就该计时）；
     * 2. 拿不到前台包名时退化为「有声音 或 屏幕亮」；
     * 3. 两者都没有才认为没在看。
     */
    fun isWatching(): Boolean {
        val pkg = foregroundPackage()
        if (pkg != null) {
            val verdict = when {
                pkg == self -> Combo(false, "自家界面（$pkg）")
                pkg in SYSTEM_UI_PACKAGES -> Combo(false, "系统设置页（$pkg）")
                isLauncher(pkg) -> {
                    // 桌面也计时：亮屏就按在看算，息屏仍不计，避免待机整夜累计
                    val screenOn = isScreenOn()
                    Combo(screenOn, if (screenOn) "桌面亮屏（$pkg）" else "桌面息屏（$pkg）")
                }
                else -> Combo(true, "正在看（$pkg）")
            }
            lastDecision = verdict.label
            return verdict.watching
        }

        // 判不出前台包名：用音频活性 + 亮屏兜底
        val playing = try {
            am.isMusicActive
        } catch (t: Throwable) {
            false
        }
        val screenOn = isScreenOn()
        val watching = playing || screenOn
        lastDecision = when {
            playing -> "判不出前台，有音频输出"
            screenOn -> "判不出前台，屏幕亮"
            else -> "判不出前台，且无声、屏灭"
        }
        return watching
    }

    private data class Combo(val watching: Boolean, val label: String)

    /** 给界面展示用的判定说明 */
    fun modeLabel(): String = when {
        hasUsageAccess() -> "严格模式（前台应用判定）"
        else -> "宽松模式（音频活性判定，建议授予使用情况权限）"
    }

    /** 给设置页诊断用：当前前台包名 + 最近一次判定结论 */
    fun statusLabel(): String {
        val pkg = foregroundPackage() ?: "未知"
        return "$pkg｜$lastDecision"
    }
}
