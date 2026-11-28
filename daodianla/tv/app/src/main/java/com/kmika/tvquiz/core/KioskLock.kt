package com.kmika.tvquiz.core

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.kmika.tvquiz.service.GuardDeviceAdmin

/**
 * 设备所有者 + Lock Task（根本方案）。
 *
 * 背景：1.0.23 及以前，答题页被 HOME 顶掉后靠"自己 startActivity 拉回"+"守护服务轮询补弹"，
 * 这两条通道都是"后台启动 Activity"，在施加 BAL 限制的电视 ROM 上会被系统静默丢弃，
 * 现象就是按 HOME 直接回桌面、再也不回来。
 *
 * 本类改为系统层禁用 HOME：
 * - 仅当本应用是 device owner 时生效（`dpm set-device-owner` 一次性授权）；
 * - 进入答题页（onResume，且有未答完的会话）时 setLockTaskPackages + startLockTask；
 * - 离开答题页（onPause / onDestroy，含答对收窗、家长进设置页）立刻 stopLockTask；
 * - 非 device owner 时 enter() 直接返回 false，完全不影响原有的拉回链路。
 */
object KioskLock {

    private const val TAG = "KioskLock"

    /** 白名单包（Lock Task 允许运行的应用）。 */
    fun allowedPackages(ctx: Context): Array<String> = arrayOf(ctx.packageName)

    /** 管理组件：GuardDeviceAdmin（实际定义在 service/GuardRevivalListener.kt 内）。 */
    fun adminComponent(ctx: Context): ComponentName =
        ComponentName(ctx.packageName, GuardDeviceAdmin::class.java.name)

    fun isDeviceOwner(ctx: Context): Boolean = try {
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        dpm.isDeviceOwnerApp(ctx.packageName)
    } catch (t: Throwable) {
        Log.w(TAG, "读取 device owner 状态失败: ${t.message}")
        false
    }

    fun isAdminActive(ctx: Context): Boolean = try {
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        dpm.isAdminActive(adminComponent(ctx))
    } catch (t: Throwable) {
        false
    }

    /**
     * Lock Task 放行的系统 UI。
     *
     * 只放行"全局操作"（关机/重启弹窗）。HOME、RECENTS、通知栏、输入法一律不放行 ——
     * HOME 被放行就等于白锁，输入法按 Lock Task 规范在锁屏态下仍可正常弹出软键盘，
     * 不需要额外开 allow IME 权限，避免引入 HOME 同级风险。
     */
    private fun allowedFeatures(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS
        } else {
            0
        }

    /**
     * 本机是否已判定「上锁会夺走答题页焦点」。
     *
     * 少数电视 ROM 在 startLockTask 后会把焦点交给 systemui，DPAD 事件全部丢失，
     * 表现就是答题页按 OK 没反应。这类机型只能放弃锁 HOME，退回原回拉链路。
     */
    @Volatile
    private var lockUnsupported = false

    /** 上锁去抖：onResume 与 onWindowFocusChanged 会连续触发 */
    @Volatile
    private var lastEnterAt = 0L
    private const val ENTER_DEBOUNCE_MS = 2_000L

    fun isLockUnsupported(): Boolean = lockUnsupported

    /** 仅用于界面展示；API 22 读不到全局锁态，返回 false 不代表未上锁。 */
    fun isLocked(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
        } else {
            false
        }
    } catch (t: Throwable) {
        false
    }

    /**
     * 进入答题会话：上锁。
     *
     * @return true 表示当前已处于 Lock Task（本次新上锁或此前已锁）；false 表示非 device owner
     *         或上锁失败，调用方不应改变原有行为假设。
     */
    fun enter(activity: Activity): Boolean {
        // 总开关（默认开）：关掉就完全走原「回拉 + 无障碍看门狗」链路。
        if (!Settings.kioskEnabled) {
            Log.i(TAG, "锁 HOME 开关关闭，跳过上锁（沿用原拉回逻辑）")
            return false
        }
        // 家长正要/正在操作系统设置、安装器、浏览器：此时上锁会把这些界面直接挡掉。
        if (ExternalUi.isHeld()) {
            Log.i(TAG, "外部界面豁免中，跳过上锁")
            return false
        }
        // 本 ROM 已知「上锁即夺焦点」：本次进程内永久降级，别再锁死一次答题页。
        if (lockUnsupported) {
            Log.i(TAG, "本机已判定上锁会夺焦点，降级为不回锁")
            return false
        }
        if (!isDeviceOwner(activity)) {
            Log.i(TAG, "非 device owner，跳过上锁（沿用原拉回逻辑）")
            return false
        }
        // 去抖：onResume / onWindowFocusChanged 会连续调用，2 秒内只真正执行一次。
        val now = SystemClock.elapsedRealtime()
        if (now - lastEnterAt < ENTER_DEBOUNCE_MS) return true
        // API 22 读不到 lockTaskModeState，这里只作为「已锁就别重复 startLockTask」的优化，
        // 绝不能反过来当作「没锁」的判据（否则锁住之后永远解不开）。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && isLocked(activity)) return true
        return try {
            val dpm = activity.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val admin = adminComponent(activity)
            dpm.setLockTaskPackages(admin, allowedPackages(activity))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm.setLockTaskFeatures(admin, allowedFeatures())
            }
            activity.startLockTask()
            lastEnterAt = SystemClock.elapsedRealtime()
            Log.i(TAG, "startLockTask ok features=${allowedFeatures()}")
            verifyFocusAfterLock(activity)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "startLockTask 失败: ${t.message}")
            // 失败也要记时间：否则 onResume / 换题补锁会一秒重试一次，日志刷屏且耗电
            lastEnterAt = SystemClock.elapsedRealtime()
            false
        }
    }

    /**
     * 上锁后焦点校验（1.0.24 真机事故的保险）：
     * 锁态下如果答题页窗口没拿到焦点，DPAD 事件会送到 systemui，用户看到的就是"OK 没反应"。
     * 这里延迟复查一次，仍失焦就主动解锁（fail-open）——宁可不锁 HOME，也不能锁死答题。
     */
    private fun verifyFocusAfterLock(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        // 连续复核 3 次（约 1.8 秒）：startLockTask 瞬间系统会短暂重排窗口，
        // 单次判断容易误判成「失焦」，一旦误降级就再也不会锁 HOME 了。
        val check = object : Runnable {
            private var attempt = 0
            override fun run() {
                if (activity.isFinishing ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed)
                ) {
                    return
                }
                if (activity.hasWindowFocus()) {
                    Log.i(TAG, "上锁后窗口焦点正常")
                    return
                }
                // 页面已经不在前台（切后台 / 被系统页覆盖）：不是「上锁夺焦点」，
                // 不能据此降级，否则家长跳一次系统设置就永久丢掉锁 HOME 能力
                if (!decor.isShown) return
                if (attempt < 2) {
                    attempt++
                    decor.postDelayed(this, 600L)
                    return
                }
                Log.w(TAG, "上锁后窗口持续失焦，主动解锁避免锁死答题")
                lockUnsupported = true
                RunLog.add("锁任务", "上锁后窗口持续失焦，已降级为不回锁（本机 ROM 不支持）")
                exit(activity)
            }
        }
        decor.postDelayed(check, 600L)
    }

    /**
     * 离开答题会话：解锁。
     *
     * 关键：不能拿 isLocked 当前置条件。API 22 上 lockTaskModeState 恒为 NONE，
     * 一旦锁住就永远走不到 stopLockTask —— 家长进设置页、跳系统设置、装更新后，
     * 全部被锁在当前界面出不来。这里无条件尝试，异常吞掉。
     */
    fun exit(activity: Activity) {
        try {
            // 未处于锁任务时不重复调用：多路径收窗会连着调 exit，重复 stopLockTask 只会刷异常日志
            if (!isLocked(activity)) {
                lastEnterAt = 0L
                return
            }
            activity.stopLockTask()
            Log.i(TAG, "stopLockTask ok")
        } catch (t: Throwable) {
            // 未处于锁任务时调用会抛异常，属于正常情况，降级为 debug
            Log.d(TAG, "stopLockTask 忽略: ${t.message}")
        } finally {
            lastEnterAt = 0L
        }
    }

    /** 设置页展示文案。 */
    fun describe(ctx: Context): String = when {
        isDeviceOwner(ctx) -> "已激活（HOME 由系统禁用）"
        isAdminActive(ctx) -> "未激活（当前仅有设备管理员，HOME 仍可能回桌面）"
        else -> "未激活（HOME 可能回桌面）"
    }

    /** 设置页可一键复制的授权命令。 */
    fun adbCommand(ctx: Context): String =
        "adb shell dpm set-device-owner ${ctx.packageName}/${GuardDeviceAdmin::class.java.name}"

    /**
     * 授权前的准备命令。
     *
     * 本应用为同步自愈通道登记了系统账户，而 `dpm set-device-owner` 要求设备无任何账户，
     * 所以先在电脑上跑这一条，把本应用自己的账户摘掉（数据与设置都不受影响）。
     */
    fun prepareCommand(ctx: Context): String =
        "adb shell am broadcast -a com.kmika.tvquiz.action.PREPARE_OWNER " +
            "-n ${ctx.packageName}/com.kmika.tvquiz.service.OwnerPrepReceiver"
}
