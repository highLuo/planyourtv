package com.kmika.tvquiz.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.notification.NotificationListenerService
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings

/**
 * 通知监听复活通道（改造项 ⑥）。
 *
 * ## 定位
 *
 * 这是「第五条」拉起通道，和同步框架、无障碍、闹钟、JobScheduler 并列：
 * 家长在系统里授权通知使用权后，系统会长期持有本服务的连接，
 * ROM 清理第三方进程时通常会把这个连接重建起来 —— 于是进程又能被拉回来。
 *
 * ## 隐私红线
 *
 * **只做拉起，不读通知内容**：
 * - 不重写 `onNotificationPosted` / `onNotificationRemoved`，不调用
 *   `getActiveNotifications()`，不解析任何 extras；
 * - 不申请读取通知的持久化目录，不落盘任何通知文本；
 * - 本文件的全部逻辑只发生在 `onListenerConnected`（连接建立的那一刻）。
 */
class GuardRevivalListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        try {
            RunLog.add("自启", "通知监听通道已连接，执行自愈")
            GuardRepair.ensureAndHeal(this, "通知监听")
            if (Settings.enabled && !GuardService.isRunning) {
                GuardService.start(this)
                GuardKeeper.schedule(this)
                GuardJobService.schedule(this)
                RunLog.add("自启", "通知监听通道拉起守护：${if (GuardService.isRunning) "成功" else "待确认"}")
            }
        } catch (t: Throwable) {
            RunLog.add("自启", "通知监听通道拉起失败：${t.message}")
        }
    }

    /**
     * 连接被系统断开（ROM 清理、家长关开关）：请求重连。
     *
     * `requestRebind` 是 API 24 起的方法；低版本没有等价 API，
     * 靠心跳闹钟照样能把它拉回来，所以这里直接吞掉异常。
     */
    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        RunLog.add("自启", "通知监听通道被断开")
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                requestRebind(ComponentName(this, GuardRevivalListener::class.java))
            }
        } catch (t: Throwable) {
            // 重连失败不影响其他通道
        }
    }

    companion object {
        /** 设置页展示与 adb 授权命令用的组件名（`包名/全类名`） */
        fun componentName(ctx: Context): String =
            "${ctx.packageName}/${GuardRevivalListener::class.java.name}"
    }
}

/**
 * 设备管理器（改造项 ⑩ 防卸载）。
 *
 * ## 作用
 *
 * 激活后家长要卸载本应用，必须先去「设备管理器」里取消激活；
 * 取消时系统会弹出 [onDisableRequested] 返回的文案 —— 给孩子一次劝退，
 * 也给家长一个明显的确认关口。策略集为空（不申请任何真正的高危能力），
 * 不锁屏、不清数据、不改密码。
 *
 * ## 边界
 *
 * 设备管理器**不能真正阻止卸载**（真正的阻止需要 Device Owner / 企业配置）。
 * 这里只提高摩擦与可发现性，属于「防误删 + 防随手卸载」级别，不是安全边界。
 */
class GuardDeviceAdmin : android.app.admin.DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        RunLog.add("防护", "防卸载保护已激活")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        RunLog.add("防护", "防卸载保护已被取消激活")
    }

    /** 家长点「取消激活」时系统弹出的提示：明确告知后果，但不阻拦 */
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence =
        "取消后，孩子可以在系统里直接卸载「电视小卫士」，观看管控与答题提醒将立即失效。" +
            "如果只是想暂时停用管控，请返回 App 关闭「守护总开关」，不必取消此项。"
}
