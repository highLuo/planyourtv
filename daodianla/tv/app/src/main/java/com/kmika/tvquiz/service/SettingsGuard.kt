package com.kmika.tvquiz.service

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings as SysSettings
import android.util.Log
import com.kmika.tvquiz.SettingsActivity
import com.kmika.tvquiz.core.PinStore
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings

/**
 * 系统设置拦截（改造项 ⑨）。
 *
 * ## 为什么拦系统设置
 *
 * 孩子最容易破解管控的地方就是系统设置：关掉无障碍、关掉通知使用权、
 * 清理应用数据、甚至直接卸载。所以管控期间只要孩子进了系统设置，
 * 就弹一道整屏题（仍是 [com.kmika.tvquiz.QuizActivity]），答题期间家长不在场
 * 就没法继续操作 —— 这是「提高破解成本」而不是「禁止」。
 *
 * ## 包名怎么来
 *
 * 不能硬编码一个 `com.android.settings`：电视 ROM 五花八门
 * （`com.android.settings` / `com.android.tv.settings` / `com.google.android.tv.settings`，
 * 还有厂商改名的）。这里三条路合并：
 * 1. `PackageManager.resolveActivity(ACTION_SETTINGS)` 解析真实处理者；
 * 2. `queryIntentActivities(ACTION_SETTINGS)` 把候选全收进来；
 * 3. 三家常用户包名兜底（有些 ROM 的 Settings 是内部组件，不响应隐式 Intent）。
 *
 * ## 放行条件
 *
 * - 守护总开关关闭时不拦；
 * - 家长会话有效（[PinStore.isParentSessionValid]，验证后 120 秒）时放行；
 * - 本次弹题后 120 秒内不重复弹（孩子没答完题就退出来的情况，避免连环弹）。
 */
object SettingsGuard {

    private const val TAG = "SettingsGuard"

    /** 常见电视/手机设置包名兜底 */
    private val FALLBACK_PACKAGES = setOf(
        "com.android.settings",
        "com.android.tv.settings",
        "com.google.android.tv.settings",
        "com.android.settings.intelligence"
    )

    /** 拦截冷却：拦过一次后 120 秒内不再拦 */
    private const val BLOCK_COOLDOWN_MS = 120_000L

    /**
     * 应用主动跳转系统设置时的默认放行时长。
     *
     * 家长用遥控器在系统设置里翻页、勾选很慢，2 分钟经常不够（设备管理员授权页尤其慢），
     * 因此放宽到 5 分钟。窗口仍然是「一次性」的：离开系统设置包集合立即作废，
     * 不会变成常驻放行。
     */
    const val GRANT_DEFAULT_MS = 300_000L

    /**
     * 放行窗口刚建立时的过渡期。
     *
     * 家长点按钮到系统设置页真正起来之间，前台还停在「本应用」，这段时间不能算
     * 「离开设置包集合」，否则窗口刚开就被自己作废。
     */
    private const val GRANT_GRACE_MS = 4_000L

    /** 设备管理员授权页的 Activity 简单类名（不同 ROM 的三种写法都收敛到这两个名字） */
    private val GRANT_PAGE_CLASS_NAMES = setOf("DeviceAdminAdd", "DeviceAdminAddActivity")

    /** 前台类名记录的有效期，过期不再作为放行依据（避免拿旧类名长期放行） */
    private const val CLASS_FRESH_MS = 8_000L

    @Volatile
    private var cachedPackages: Set<String>? = null

    @Volatile
    private var lastBlockAt = 0L

    // ---------------- 应用主动跳转的一次性放行窗口 ----------------

    /** 窗口起点（elapsedRealtime，0 表示没有窗口） */
    @Volatile
    private var grantFrom = 0L

    /** 窗口截止时间（0 表示没有窗口） */
    @Volatile
    private var grantUntil = 0L

    /** 本次窗口是否已经被用掉（真的进到系统设置页了），仅用于日志与结论判定 */
    @Volatile
    private var grantConsumed = false

    /** 是否已经观察到「前台落在系统设置包集合」 */
    @Volatile
    private var grantReached = false

    // ---------------- 前台跟踪 ----------------

    @Volatile
    private var lastSeenPkg: String? = null

    @Volatile
    private var lastSeenClass: String? = null

    @Volatile
    private var lastSeenClassPkg: String? = null

    @Volatile
    private var lastSeenClassAt = 0L

    /** 上一 tick 是否已在授权页白名单上（只在翻转时写日志，避免每秒刷屏） */
    @Volatile
    private var onGrantPage = false

    /** 系统设置的包名集合（首次调用解析，之后缓存） */
    fun settingsPackages(ctx: Context): Set<String> {
        cachedPackages?.let { return it }
        val set = HashSet<String>(FALLBACK_PACKAGES)
        val pm = ctx.packageManager
        val intent = Intent(SysSettings.ACTION_SETTINGS).addCategory(Intent.CATEGORY_DEFAULT)
        try {
            pm.resolveActivity(intent, 0)?.activityInfo?.packageName?.let { set.add(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "解析 ACTION_SETTINGS 失败: ${t.message}")
        }
        try {
            pm.queryIntentActivities(intent, 0).forEach { ri ->
                ri.activityInfo?.packageName?.let { set.add(it) }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "查询设置页候选失败: ${t.message}")
        }
        cachedPackages = set
        return set
    }

    fun isSettingsPackage(ctx: Context, pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return false
        return settingsPackages(ctx).contains(pkg)
    }

    // ---------------------------------------------------------------- 放行窗口

    /**
     * 开启一次「应用主动跳转」的放行窗口。
     *
     * 家长在本应用设置页点「去系统设置授权」这类按钮时调用：接下来 [durationMs] 内
     * 只要前台落在系统设置包集合里就不弹题，避免家长被自己的拦截逻辑拉回设置界面。
     *
     * 窗口不是常驻的：
     * - 前台一旦离开系统设置包集合（含回到本应用自己界面）立即作废；
     * - 到期自动作废；
     * - 过渡期（[GRANT_GRACE_MS]）过了还没进到设置页也算跳转失败，直接作废。
     */
    fun grantEntry(label: String = "设置项", durationMs: Long = GRANT_DEFAULT_MS) {
        val now = SystemClock.elapsedRealtime()
        grantFrom = now
        grantUntil = now + durationMs.coerceAtLeast(GRANT_GRACE_MS * 2)
        grantConsumed = false
        grantReached = false
        // 重新等「前台进入设置包集合」这一次跃迁，历史包名不参与判定
        lastSeenPkg = null
        RunLog.add("放行", "主动跳转系统设置（$label），放行 ${durationMs / 1000} 秒")
    }

    /** 当前是否有有效的放行窗口（给日志/诊断用） */
    fun isGrantWindowActive(): Boolean =
        grantUntil > SystemClock.elapsedRealtime()

    private fun revokeGrant(reason: String) {
        val reached = grantReached
        grantFrom = 0L
        grantUntil = 0L
        grantConsumed = false
        grantReached = false
        if (reached) RunLog.add("放行", "放行窗口作废：$reason")
    }

    /**
     * 记录当前前台 Activity 类名。
     *
     * 使用情况事件（MOVE_TO_FOREGROUND 自带 className）与无障碍窗口变化事件都能调用，
     * 只为「设备管理员授权页」类名白名单服务。
     */
    fun noteForegroundActivity(pkg: String?, className: String?) {
        if (className.isNullOrEmpty()) return
        lastSeenClass = className
        lastSeenClassPkg = pkg
        lastSeenClassAt = SystemClock.elapsedRealtime()
    }

    /** 设备管理员授权页判定：只认 Activity 简单类名，不放行设置主页等其它页面 */
    fun isGrantPage(className: String?): Boolean {
        if (className.isNullOrEmpty()) return false
        val simple = className.substringAfterLast('.').substringAfterLast('$')
        return GRANT_PAGE_CLASS_NAMES.any { it.equals(simple, ignoreCase = true) }
    }

    /**
     * 当前是否应该拦。
     *
     * 判定顺序（先放行后拦截，保证家长的操作永远不会被自己拦下）：
     * 1. 管控总开关关闭 → 不拦；
     * 2. 前台是设备管理员授权页（类名白名单，不看包名）→ 放行（该页只能激活/取消激活，改不了网络与权限）；
     * 3. 应用主动跳转的放行窗口有效且前台仍在系统设置包集合 → 放行；
     * 4. 前台离开系统设置包集合 / 窗口到期 / 跳转失败 → 作废窗口，继续往下判；
     * 5. 家长设置页开着 / 家长会话有效 / 冷却未过 → 放行；
     * 6. 其余进系统设置的情况 → 拦。
     */
    fun shouldBlock(ctx: Context, foreground: String?, foregroundClass: String? = null): Boolean {
        if (!Settings.enabled) return false
        val now = SystemClock.elapsedRealtime()

        // 使用情况事件带出来的类名最可信（包名与类名同源），优先写入
        if (!foregroundClass.isNullOrEmpty()) {
            lastSeenClass = foregroundClass
            lastSeenClassPkg = foreground
            lastSeenClassAt = now
        }

        val inSettings = isSettingsPackage(ctx, foreground)
        if (!foreground.isNullOrEmpty()) lastSeenPkg = foreground

        // 设备管理员授权页白名单：只认前台 Activity 的简单类名，不再要求包名属于系统设置集合。
        // 不同电视 ROM 的授权页可能由厂商包提供（com.miui.securitycenter、com.mediatek.security、
        // com.hisense.* 等），按包名校验会漏放行导致家长被自己的拦截逻辑拉回。类名仍然受
        // CLASS_FRESH_MS 时效约束，避免拿旧类名长期放行。
        val classFresh = lastSeenClass != null && now - lastSeenClassAt <= CLASS_FRESH_MS
        if (classFresh && isGrantPage(lastSeenClass)) {
            if (!onGrantPage) {
                onGrantPage = true
                val hitPkg = lastSeenClassPkg ?: foreground ?: "未知"
                RunLog.add("放行", "放行 设备管理员授权页（$hitPkg/$lastSeenClass）")
            }
            return false
        }
        onGrantPage = false

        // 窗口到期即作废，避免残留成常驻放行
        if (grantUntil > 0L && now > grantUntil) revokeGrant("放行窗口已到期")

        if (grantUntil > now) {
            if (inSettings) {
                // 真的进到系统设置里了：本次跳转放行
                if (!grantReached) {
                    grantReached = true
                    grantConsumed = true
                    RunLog.add("放行", "已进入系统设置（$foreground），本次跳转不弹题")
                }
                return false
            }
            // 过渡期内前台还停在本应用，不算离开；过渡期过后仍未进设置页说明跳转被打断
            if (now - grantFrom > GRANT_GRACE_MS) {
                revokeGrant("前台未进入系统设置（${foreground ?: "未知"}）")
            }
            return false
        }

        if (!inSettings) {
            return false
        }

        // 家长正在操作本应用的设置页，不算「进系统设置」
        if (SettingsActivity.isOpen) return false
        // 家长会话（验证 PIN 后 120 秒）内不拦，注意这里不做续期
        if (PinStore.isParentSessionValid(ctx, touch = false)) return false
        return lastBlockAt <= 0L || now - lastBlockAt > BLOCK_COOLDOWN_MS
    }

    fun markBlocked() {
        lastBlockAt = android.os.SystemClock.elapsedRealtime()
        RunLog.add("拦截", "检测到进入系统设置，弹出整屏答题")
    }
}
