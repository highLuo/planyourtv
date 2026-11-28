package com.kmika.tvquiz.core

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

/**
 * 桌面图标隐藏器（防卸载档位 1 的核心）。
 *
 * 清单里对外暴露的桌面入口挂在 activity-alias [ALIAS_CLASS] 上，真正的
 * [com.kmika.tvquiz.MainActivity] 不带 LAUNCHER 声明。因此只要把 alias 关掉：
 *
 * - 桌面 / 应用列表里的图标彻底消失，孩子翻不到「长按 → 应用信息 → 卸载」这条常规路径；
 * - 家长依旧可以靠「答题弹窗长按 MENU 3 秒 → 输 PIN」或通知栏进入家长设置页；
 * - 设置页里把「隐藏桌面图标」关掉即可原样恢复，无需重装。
 *
 * 注意：这不是真正的卸载保护（系统设置里仍能看到本应用并卸载），
 * 只是显著提高门槛；要真正拦住卸载得上 Device Owner（档位 2）。
 */
object IconHider {

    private const val TAG = "IconHider"

    /** 与 AndroidManifest 中 activity-alias 的 android:name 保持一致 */
    private const val ALIAS_CLASS = "com.kmika.tvquiz.LauncherAlias"

    private fun alias(ctx: Context) = ComponentName(ctx.packageName, ALIAS_CLASS)

    /** alias 当前是否真的处于「已禁用」状态（以系统 PackageManager 为准，不信偏好） */
    fun isActuallyHidden(ctx: Context): Boolean = runCatching {
        when (ctx.packageManager.getComponentEnabledSetting(alias(ctx))) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> true

            else -> false
        }
    }.getOrElse { t ->
        Log.w(TAG, "读取组件状态失败: ${t.message}")
        false
    }

    /**
     * 按偏好落一次实际状态。返回是否成功。
     *
     * 偏好写成功、组件切换失败时回滚偏好，避免界面显示「已隐藏」但图标还在。
     */
    fun setIconHidden(ctx: Context, hidden: Boolean): Boolean {
        val ok = apply(ctx, hidden)
        if (ok) {
            Settings.iconHidden = hidden
        } else {
            Settings.iconHidden = isActuallyHidden(ctx)
        }
        return ok
    }

    /** 只切组件，不改偏好 */
    fun apply(ctx: Context, hidden: Boolean): Boolean = runCatching {
        val state = if (hidden) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        ctx.packageManager.setComponentEnabledSetting(
            alias(ctx),
            state,
            PackageManager.DONT_KILL_APP
        )
        Log.i(TAG, if (hidden) "桌面图标已隐藏" else "桌面图标已恢复")
        true
    }.getOrElse { t ->
        Log.e(TAG, "切换桌面图标失败: ${t.message}", t)
        false
    }

    /**
     * 进程启动时校准一次。
     *
     * 覆盖两种状态漂移：① 系统/刷机把组件恢复成默认启用；② 覆盖安装 APK 后 alias
     * 回到 manifest 默认值。家长选过「隐藏图标」，重装完也必须继续隐藏。
     */
    fun sync(ctx: Context) {
        val want = Settings.iconHidden
        if (want != isActuallyHidden(ctx)) {
            apply(ctx, want)
        }
    }

    /**
     * 1.0.18：隐藏桌面图标功能已整体移除。
     *
     * 老版本把 alias 设成了 COMPONENT_ENABLED_STATE_DISABLED，这个状态存在系统里，
     * 覆盖安装不会自动复原。所以每次进程启动都无条件校准一次：只要发现组件处于禁用
     * 状态就强制放回来，顺手把历史偏好清零，保证升级后桌面图标一定可见。
     */
    fun forceRestore(ctx: Context) {
        if (Settings.iconHidden) Settings.iconHidden = false
        if (!isActuallyHidden(ctx)) return
        val ok = apply(ctx, false)
        RunLog.add(
            "Icon",
            "1.0.18 已移除「隐藏桌面图标」功能，启动时自动恢复桌面图标（${if (ok) "成功" else "失败"}）"
        )
    }

    /** 家长入口文案，设置页展示用 */
    fun parentEntryHint(): String = "桌面图标 / 答题页右下角齿轮"
}
