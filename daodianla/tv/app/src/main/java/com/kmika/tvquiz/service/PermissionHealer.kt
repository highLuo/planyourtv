package com.kmika.tvquiz.service

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings as SysSettings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import android.accessibilityservice.AccessibilityServiceInfo
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings

/**
 * 深度自愈（改造项 ②）：持 WRITE_SECURE_SETTINGS 时，把本应用无障碍组件直接补回系统列表。
 *
 * ## 解决什么问题
 *
 * 无障碍通道是抗 ROM 自启拦截的最后一条路，但它本身很脆：
 * - 部分 ROM 的「无障碍快捷关闭」/ 系统管家清理后，会把本服务从
 *   `enabled_accessibility_services` 里摘掉，家长再也收不到任何自启拉起；
 * - 还有一类故障是「串还在、但服务没连上」（系统 bind 失败 / 服务被强停），
 *   这时设置页显示「已开启」，实际按键过滤和自启拉起全都不工作。
 *
 * 拿到 `adb shell pm grant com.kmika.tvquiz android.permission.WRITE_SECURE_SETTINGS`
 * 之后，应用就能自己修这两类问题，不用再让家长去系统设置里翻。
 *
 * ## 安全边界（非常重要）
 *
 * 1. **只追加自己那一段**：读回原有列表，往里追加 `<包名>/<全类名>`，
 *    绝不覆盖其他无障碍服务（覆盖会把家长的读屏、语音助手一起关掉）；
 * 2. **未授权静默跳过**：没有 WRITE_SECURE_SETTINGS 时不写、不报错、不打扰家长；
 * 3. **摘除重连限 10 分钟一次**：摘除会让无障碍短暂中断，反复摘写会被系统判为滥用；
 * 4. 全程不读取任何屏幕内容，本模块只碰两个系统开关字符串。
 */
object PermissionHealer {

    private const val TAG = "PermissionHealer"

    /** 深度自愈依赖的签名级权限，只能由 adb / 系统签名授予 */
    const val PERM_WRITE_SECURE_SETTINGS = "android.permission.WRITE_SECURE_SETTINGS"

    private const val KEY_ENABLED_SERVICES = "enabled_accessibility_services"
    private const val KEY_A11Y_ENABLED = "accessibility_enabled"

    /** 系统通知使用权列表（`包名/全类名:包名/全类名`），同样只能由持权应用写入 */
    private const val KEY_NOTIFY_LISTENERS = "enabled_notification_listeners"

    /** 「串在但未连接」时摘掉再补回的冷却时间：10 分钟 */
    private const val REWIRE_COOLDOWN_MS = 10 * 60_000L

    /** 摘除与补回之间的间隔：给系统一点时间真正解绑 */
    private const val REWIRE_GAP_MS = 1500L

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var rewiring = false

    @Volatile
    private var lastRewireAt = 0L

    // ------------------------------------------------------------------ 权限判定

    /**
     * 是否持有 WRITE_SECURE_SETTINGS。
     *
     * 用 [PackageManager.checkPermission] 而不是 try/catch 写开关：
     * 后者只能证明「这次写失败」，无法区分「没授权」和「ROM 只读」，
     * 而 checkPermission 在 API 22 就可用，语义明确。
     */
    fun hasWriteSecureSettings(ctx: Context): Boolean = try {
        ctx.packageManager.checkPermission(PERM_WRITE_SECURE_SETTINGS, ctx.packageName) ==
            PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    /** 本应用无障碍组件的完整写法（`包名/全类名`），系统认这个格式 */
    fun accessibilityComponent(ctx: Context): String =
        "${ctx.packageName}/${ctx.packageName}.service.GuardAccessibilityService"

    /** 本应用通知监听组件（复活通道）的完整写法 */
    fun notificationListenerComponent(ctx: Context): String =
        "${ctx.packageName}/${ctx.packageName}.service.GuardRevivalListener"

    // ------------------------------------------------------------------ 主入口

    /**
     * 执行一次自愈。**任意线程可调**，内部写系统设置是轻量 IPC，不会阻塞。
     *
     * @return true 表示本次真的改写了系统设置；false = 未授权 / 无需修改 / 写失败
     */
    fun heal(ctx: Context, reason: String): Boolean {
        val app = ctx.applicationContext
        if (!hasWriteSecureSettings(app)) return false
        if (!Settings.enabled) return false

        val comp = accessibilityComponent(app)
        val current = readServices(app)
        val contains = current.contains(comp)
        var wrote = false

        if (!contains) {
            // 情况一：串里没有本服务 —— 直接追加，保留厂商段原样
            wrote = writeServices(app, appendTo(current, comp), reason)
        } else if (isEnabledButNotConnected(app)) {
            // 情况二：串在但服务没连上 —— 先摘再补，逼系统重新 bind
            if (canRewire()) {
                rewiring = true
                lastRewireAt = SystemClock.elapsedRealtime()
                val stripped = removeFrom(current, comp)
                writeServices(app, stripped, "$reason（先摘除等待重连）")
                RunLog.add("自愈", "$reason：无障碍串在但未连接，已摘除，${REWIRE_GAP_MS}ms 后补回")
                handler.postDelayed({
                    try {
                        val latest = readServices(app)
                        writeServices(app, appendTo(latest, comp), "$reason（补回）")
                        ensureA11yEnabled(app)
                    } catch (t: Throwable) {
                        Log.w(TAG, "补回无障碍组件失败: ${t.message}")
                    } finally {
                        rewiring = false
                    }
                }, REWIRE_GAP_MS)
                wrote = true
            }
        }

        // 无论列表有没有动，开关本身必须是 1，否则列表写了也不生效
        if (ensureA11yEnabled(app)) wrote = true

        // 持权时顺手把「通知监听复活通道」也补上：家长不必再去系统里翻通知使用权
        if (ensureNotificationListener(app, reason)) wrote = true

        // 串补回来了，顺手把守护拉起来（守护总开关关着时不打扰）
        if (Settings.enabled && !GuardService.isRunning) {
            GuardService.start(app)
            GuardKeeper.schedule(app)
            RunLog.add("自愈", "$reason：已补回无障碍串并拉起守护")
        }
        return wrote
    }

    // ------------------------------------------------------------------ 系统设置读写

    private fun readServices(ctx: Context): String = try {
        SysSettings.Secure.getString(ctx.contentResolver, KEY_ENABLED_SERVICES)
            ?.trim()
            ?.takeUnless { it.isEmpty() || it == "null" }
            ?: ""
    } catch (t: Throwable) {
        Log.w(TAG, "读取无障碍列表失败: ${t.message}")
        ""
    }

    private fun writeServices(ctx: Context, value: String, reason: String): Boolean = try {
        SysSettings.Secure.putString(ctx.contentResolver, KEY_ENABLED_SERVICES, value)
        Log.i(TAG, "写回无障碍列表($reason): $value")
        true
    } catch (t: Throwable) {
        Log.w(TAG, "写无障碍列表被拒: ${t.message}")
        RunLog.add("自愈", "$reason：写无障碍列表被系统拒绝（${t.javaClass.simpleName}）")
        false
    }

    private fun ensureA11yEnabled(ctx: Context): Boolean = try {
        val cur = SysSettings.Secure.getInt(ctx.contentResolver, KEY_A11Y_ENABLED, 0)
        if (cur == 1) {
            false
        } else {
            SysSettings.Secure.putInt(ctx.contentResolver, KEY_A11Y_ENABLED, 1)
            true
        }
    } catch (t: Throwable) {
        Log.w(TAG, "打开无障碍总开关失败: ${t.message}")
        false
    }

    /**
     * 把本应用的通知监听组件补进 `enabled_notification_listeners`。
     *
     * 与无障碍同一套安全边界：**只追加自身、绝不覆盖**；
     * 已经包含本包名就不动，避免反复写系统设置把系统的监听连接打断。
     *
     * @return true 表示本次真的写入了系统设置
     */
    fun ensureNotificationListener(ctx: Context, reason: String): Boolean {
        if (!hasWriteSecureSettings(ctx)) return false
        val comp = notificationListenerComponent(ctx)
        val current = try {
            SysSettings.Secure.getString(ctx.contentResolver, KEY_NOTIFY_LISTENERS)
                ?.trim()
                ?.takeUnless { it.isEmpty() || it == "null" }
                ?: ""
        } catch (t: Throwable) {
            Log.w(TAG, "读取通知监听列表失败: ${t.message}")
            return false
        }
        // 认包名即可：部分 ROM 回读的类名写法有差异，按完整串比对会误判成「没开」
        if (current.contains(ctx.packageName)) return false
        return try {
            SysSettings.Secure.putString(ctx.contentResolver, KEY_NOTIFY_LISTENERS, appendTo(current, comp))
            Log.i(TAG, "写回通知监听列表($reason): $comp")
            RunLog.add("自愈", "$reason：已自动开通通知监听复活通道（只追加本应用，未改动其他监听）")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "写通知监听列表被拒: ${t.message}")
            RunLog.add("自愈", "$reason：写通知监听列表被系统拒绝（${t.javaClass.simpleName}）")
            false
        }
    }

    private fun appendTo(current: String, comp: String): String {
        val list = current.split(':').map { it.trim() }.filter { it.isNotEmpty() }
        if (list.contains(comp)) return list.joinToString(":")
        return (list + comp).joinToString(":")
    }

    private fun removeFrom(current: String, comp: String): String =
        current.split(':').map { it.trim() }.filter { it.isNotEmpty() && it != comp }.joinToString(":")

    /**
     * 「串在但未连接」判定。
     *
     * 以 AccessibilityManager 当前**真实生效**的服务列表为准：串里有、这里没有，
     * 说明系统并没有真正 bind 上（服务被强停 / bind 失败 / 系统状态错乱）。
     */
    private fun isEnabledButNotConnected(ctx: Context): Boolean = try {
        val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val live = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo?.serviceInfo?.packageName == ctx.packageName }
        // 静态连接标记也算一路证据：服务自己已连上就不必折腾
        !live && !GuardAccessibilityService.isConnected
    } catch (t: Throwable) {
        Log.w(TAG, "读取无障碍生效状态失败: ${t.message}")
        // 读不到就不做摘除重连（宁可不修，也不要把家长的无障碍搞断）
        false
    }

    private fun canRewire(): Boolean {
        if (rewiring) return false
        val now = SystemClock.elapsedRealtime()
        return lastRewireAt <= 0L || now - lastRewireAt > REWIRE_COOLDOWN_MS
    }
}
