package com.kmika.tvquiz.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kmika.tvquiz.core.RunLog

/**
 * 设备所有者授权前的一次性准备器。
 *
 * `dpm set-device-owner` 要求设备上不能有任何账户，而本应用为了同步自愈通道
 * 自己登记了 `guard / com.kmika.tvquiz` 账户，会直接把授权命令顶回去。
 *
 * 用法（电脑上执行，一条命令）：
 * ```
 * adb shell am broadcast -a com.kmika.tvquiz.action.PREPARE_OWNER \
 *   -n com.kmika.tvquiz/com.kmika.tvquiz.service.OwnerPrepReceiver
 * ```
 *
 * 只做两件事：暂停同步通道、移除本应用自己的那一个账户。
 * 设置为设备所有者后，[GuardSyncSetup] 会自动恢复登记。
 * 不读取、不修改任何用户数据，也不影响其它应用的账户。
 */
class OwnerPrepReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val ok = GuardSyncSetup.pauseForOwnerSetup(context)
        RunLog.add(
            "防护",
            if (ok) "已移除同步账户，可执行 set-device-owner" else "移除同步账户失败"
        )
    }

    companion object {
        const val ACTION = "com.kmika.tvquiz.action.PREPARE_OWNER"
    }
}
