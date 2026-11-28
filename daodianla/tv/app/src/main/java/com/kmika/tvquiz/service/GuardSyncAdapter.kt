package com.kmika.tvquiz.service

import android.accounts.Account
import android.content.AbstractThreadedSyncAdapter
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SyncResult
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import com.kmika.tvquiz.core.RunLog

/**
 * 同步适配器本体（改造项 ①）：被系统按周期 bind 时，做一次「自愈动作」。
 *
 * 注意：这里**不传输任何数据**，也不碰 settings 提供者的内容。
 * `onPerformSync` 只做三件事：
 * 1. 登记/续期同步通道（防止 ROM 清理同步配置后彻底失联）；
 * 2. 跑一次 [GuardRepair]（账户自愈 + 无障碍补回 + 拉起守护）；
 * 3. 把结果写进 SyncResult，让系统知道这次同步「成功但没数据」。
 */
class GuardSyncAdapter(context: Context, autoInitialize: Boolean) :
    AbstractThreadedSyncAdapter(context, autoInitialize) {

    override fun onPerformSync(
        account: Account?,
        extras: Bundle?,
        authority: String?,
        provider: ContentProviderClient?,
        syncResult: SyncResult?
    ) {
        val ctx = context.applicationContext
        try {
            RunLog.add("同步", "系统同步框架已 bind 本应用（authority=$authority），执行一次自愈")
            // 同步通道自身的配置也顺手校验一遍（节流在内部，不会狂刷）
            GuardSyncSetup.ensure(ctx)
            GuardRepair.ensureAndHeal(ctx, "同步框架")
            if (syncResult != null) {
                syncResult.stats.numUpdates = 0
                syncResult.delayUntil = GuardSyncSetup.SYNC_INTERVAL_S
            }
        } catch (t: Throwable) {
            Log.w(TAG, "同步自愈失败: ${t.message}")
            RunLog.add("同步", "同步自愈异常：${t.javaClass.simpleName} ${t.message}")
        }
    }

    private companion object {
        const val TAG = "GuardSyncAdapter"
    }
}

/**
 * SyncAdapter 的 Service 载体。
 *
 * Manifest 里用 `android.content.SyncAdapter` 的 intent-filter + meta-data 声明，
 * 系统会按账户/权威名找到它并 bind；`onBind` 直接交出适配器的 binder 即可。
 */
class GuardSyncService : android.app.Service() {

    private var adapter: GuardSyncAdapter? = null

    override fun onCreate() {
        super.onCreate()
        adapter = GuardSyncAdapter(applicationContext, true)
    }

    override fun onBind(intent: Intent?): IBinder? = adapter?.syncAdapterBinder

    override fun onDestroy() {
        adapter = null
        super.onDestroy()
    }

    companion object {
        /**
         * 手动触发一次同步（仅排查用）。
         *
         * 正常周期同步由系统调度，这里只在设置页「立即自检」这类场景用。
         */
        fun requestSyncNow(ctx: Context) {
            try {
                ContentResolver.requestSync(GuardSyncSetup.account(), GuardSyncSetup.AUTHORITY, Bundle.EMPTY)
            } catch (t: Throwable) {
                Log.w("GuardSyncService", "手动触发同步失败: ${t.message}")
            }
        }
    }
}
