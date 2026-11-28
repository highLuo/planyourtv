package com.kmika.tvquiz.core

import android.app.AppOpsManager
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 「能不能画悬浮层」的三源合并判定（改造项 ⑦）。
 *
 * ## 为什么不能只用 Settings.canDrawOverlays
 *
 * 电视 ROM 的权限实现极不统一，实测三类偏差：
 * 1. 系统设置里开关**显示为开**，但 [android.provider.Settings.canDrawOverlays] 返回 false
 *    （系统权限库没刷新，或国产 ROM 改了这个 API 的语义）；
 * 2. AppOps 已被 `adb shell appops set ... allow` 放行，但系统设置页里开关仍是关的；
 * 3. 上面两路都说「不行」，实际 addView 却能成功（部分 ROM 只校验 AppOps 记录）。
 *
 * 所以这里把三路结果做「或」合并：
 * - [sourceSettings]：Settings.canDrawOverlays（API 23+；低版本恒为 true，无此 API 语义）
 * - [sourceAppOps]：AppOpsManager 的 SYSTEM_ALERT_WINDOW 记录
 * - [sourceProbe]：真的 addView 一个 1×1 透明窗口再立刻移除（最接近真相，但最贵）
 *
 * ## 缓存策略
 *
 * 探测本身要碰窗口管理器，绝不能每秒跑一次：成功缓存 5 分钟，失败缓存 60 秒
 * （失败要更快复检，因为家长往往刚在系统里点完开关就回来）。
 * 便宜的 Settings/AppOps 两源每轮都读（开销可忽略），只有在两源都判否时才做探针。
 *
 * 探针必须在主线程执行；调用方若在后台线程，直接返回缓存值并异步安排一次探测。
 */
object OverlayAccess {

    private const val TAG = "OverlayAccess"

    /** 判定为「可以」后的缓存有效期 */
    private const val TTL_OK_MS = 5 * 60_000L

    /** 判定为「不可以」后的缓存有效期 */
    private const val TTL_FAIL_MS = 60_000L

    @Volatile
    private var cached = false

    @Volatile
    private var cachedAt = 0L

    /** 探针正在跑：避免每轮 tick 都叠一个探测任务 */
    @Volatile
    private var probing = false

    private val handler = Handler(Looper.getMainLooper())

    /**
     * 是否具备悬浮层能力（三源合并 + 缓存）。
     *
     * 注意：本项目 1.0.18 起已不再用悬浮窗弹题，这个判定只用于
     * 「后台启动 Activity 豁免」相关的状态展示与旧逻辑兼容，不产生任何窗口。
     */
    fun canDraw(ctx: Context): Boolean {
        val app = ctx.applicationContext

        // 便宜的两源每轮都读：任何一路说行，就不用再花代价做探针
        val settings = sourceSettings(app)
        val appOps = sourceAppOps(app)
        if (settings || appOps) {
            remember(true)
            return true
        }

        val now = SystemClock.elapsedRealtime()
        val ttl = if (cached) TTL_OK_MS else TTL_FAIL_MS
        val fresh = cachedAt > 0L && now - cachedAt < ttl
        if (fresh) return cached

        // 两源都判否：缓存也过期了，需要探针给个真相
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return probe(app)
        }
        // 后台线程（守护 tick 不在主线程时）：先用旧值，探测丢回主线程
        scheduleProbe(app)
        return cached
    }

    /** 供设置页展示三源明细，排查「明明开了却不生效」 */
    fun describe(ctx: Context): String {
        val app = ctx.applicationContext
        val s = sourceSettings(app)
        val o = sourceAppOps(app)
        val verdict = if (s || o) "可用" else if (canDraw(app)) "可用（探针成功）" else "受限"
        return "系统开关=${if (s) "开" else "关"} / AppOps=${if (o) "开" else "关"} → $verdict"
    }

    fun invalidate() {
        cachedAt = 0L
    }

    // ------------------------------------------------------------------ 三源

    /** 源一：系统设置开关。API 23 以下没有这个 API，按「不阻塞」处理 */
    private fun sourceSettings(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            android.provider.Settings.canDrawOverlays(ctx)
        } else {
            true
        }
    } catch (t: Throwable) {
        Log.w(TAG, "Settings.canDrawOverlays 异常: ${t.message}")
        false
    }

    /** 源二：AppOps 记录（adbd 授权走的就是这条，部分 ROM 只认它） */
    private fun sourceAppOps(ctx: Context): Boolean = try {
        val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val op = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW
        } else {
            // API 22 没有 OPSTR 常量，用系统内部字符串
            "android:system_alert_window"
        }
        @Suppress("DEPRECATION")
        val mode = appOps.checkOpNoThrow(op, Process.myUid(), ctx.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } catch (t: Throwable) {
        Log.w(TAG, "AppOps 读取失败: ${t.message}")
        false
    }

    /**
     * 源三：1×1 全透明探针窗口。
     *
     * 只做「能不能加上」这一件事：不加焦点、不接收触摸、加完立刻
     * [WindowManager.removeViewImmediate]，屏幕上不会出现任何可见内容。
     */
    private fun probe(ctx: Context): Boolean {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            remember(false)
            return false
        }
        var view: View? = null
        return try {
            view = View(ctx)
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            }
            val params = WindowManager.LayoutParams(
                1,
                1,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                alpha = 0f
            }
            wm.addView(view, params)
            remember(true)
            true
        } catch (t: Throwable) {
            Log.d(TAG, "悬浮层探针失败: ${t.javaClass.simpleName} ${t.message}")
            remember(false)
            false
        } finally {
            val v = view
            if (v != null) {
                try {
                    wm.removeViewImmediate(v)
                } catch (t: Throwable) {
                    Log.d(TAG, "探针移除失败: ${t.message}")
                }
            }
        }
    }

    private fun scheduleProbe(ctx: Context) {
        if (probing) return
        probing = true
        val app = ctx.applicationContext
        handler.post {
            try {
                probe(app)
            } finally {
                probing = false
            }
        }
    }

    private fun remember(ok: Boolean) {
        cached = ok
        cachedAt = SystemClock.elapsedRealtime()
    }
}
