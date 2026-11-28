package com.kmika.tvquiz.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings

/**
 * 1.0.10 守护自愈接收器。
 *
 * 守护服务被系统回收时会在 onDestroy 里排一颗 5 秒后的 AlarmManager 闹钟，
 * 由这里把服务重新拉起来；拉起失败再延迟 2 秒补一次。
 *
 * 必须静态注册在 Manifest 里：服务被回收后进程可能已死，
 * 只有静态接收器才能在闹钟到点时被系统重新拉起进程。
 *
 * 两种情况绝不拉起：家长在设置里主动停止了守护、家长还没完成首次初始化。
 */
class GuardRestartReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context?, intent: Intent?) {
        val context = ctx?.applicationContext ?: return
        val action = intent?.action ?: GuardService.ACTION_AUTO_RESTART
        if (action != GuardService.ACTION_AUTO_RESTART) return

        Settings.init(context)
        val retry = intent?.getBooleanExtra(GuardService.EXTRA_RESTART_RETRY, false) ?: false

        if (!GuardService.shouldAutoRestart()) {
            RunLog.add(
                "Guard",
                "闹钟到点但不拉起（守护开关=${Settings.enabled}，首次初始化=${Settings.guardInited}）"
            )
            return
        }
        if (GuardService.isRunning) {
            RunLog.add("Guard", "闹钟到点发现守护已在运行，无需拉起")
            return
        }

        try {
            GuardService.start(context)
            RunLog.add("Guard", "闹钟自愈：已把守护重新拉起" + if (retry) "（重试）" else "")
        } catch (t: Throwable) {
            Log.e("GuardRestartReceiver", "闹钟拉起守护失败：${t.message}")
            RunLog.add("Guard", "闹钟拉起守护失败：${t.message}，2 秒后重试一次")
            if (!retry) {
                GuardService.scheduleSelfRestart(context, 2000L, retry = true)
            }
        }
    }
}
