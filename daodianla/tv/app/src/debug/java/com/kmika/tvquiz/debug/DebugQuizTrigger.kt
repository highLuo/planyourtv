package com.kmika.tvquiz.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.kmika.tvquiz.service.GuardService

/**
 * 仅存在于 debug 包的出题触发器。
 *
 * 用途：在模拟器 / 真机上做"答题页 HOME 是否被系统吞掉"的自动化验证时，
 * 用一条 adb 广播把答题窗拉起来，不必手点设置页里的"立即测试弹窗"。
 *
 * ```
 * adb shell am broadcast -a com.kmika.tvquiz.debug.QUIZ \
 *   -n com.kmika.tvquiz/com.kmika.tvquiz.debug.DebugQuizTrigger
 * ```
 *
 * release 包不包含本类，也不在清单里声明，对正式产品零影响。
 */
class DebugQuizTrigger : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        Log.i("DebugQuizTrigger", "收到调试出题广播")
        GuardService.start(context)
        context.startService(
            Intent(context, GuardService::class.java).setAction(GuardService.ACTION_QUIZ_NOW)
        )
    }

    companion object {
        const val ACTION = "com.kmika.tvquiz.debug.QUIZ"
    }
}
