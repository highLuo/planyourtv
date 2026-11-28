package com.kmika.tvquiz.service

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.kmika.tvquiz.core.KioskLock
import com.kmika.tvquiz.core.RunLog

/**
 * 同步框架自愈通道的注册器（改造项 ①）。
 *
 * ## 为什么要借同步框架
 *
 * 电视 ROM 的自启动管理能拦开机广播、能冻结 JobScheduler、能限制闹钟，
 * 但 `AccountManager` + `SyncAdapter` 这套是系统账号体系的一部分：
 * 只要应用在系统里登记了账户与周期同步，`system_server` 会按周期
 * 主动 bind 我们的 SyncAdapter —— 这个 bind 不受第三方自启管理拦截。
 * 于是「进程被 force-stop / 被 ROM 清理」之后，多了一条由系统自己来拉起的通道。
 *
 * ## 关键参数（改动前请先看这里）
 *
 * - 账户类型 `com.kmika.tvquiz`，账户名 `guard`（系统设置里会看到这个账号）
 * - `contentAuthority = settings`：借用系统 settings 提供者做「同步锚点」。
 *   我们不真读写信箱/数据库，`onPerformSync` 只做自愈，所以借权威名称安全且不产生数据。
 * - 周期 300 秒（系统允许的最小周期 60s 起，300s 兼顾省电与及时性）
 *
 * ## 幂等性
 *
 * [ensure] 可被任意时机反复调用：账户已存在时 `addAccountExplicitly` 返回 false，
 * 我们只继续做后面的可同步性/周期同步登记，重复调用不会生成第二个账户。
 * 为避免每次心跳都跑一遍账号 IPC，内部有 10 分钟节流（[force] 可跳过）。
 */
object GuardSyncSetup {

    private const val TAG = "GuardSyncSetup"

    /** 账户类型：与 res/xml/guard_account.xml、guard_sync.xml 必须完全一致 */
    const val ACCOUNT_TYPE = "com.kmika.tvquiz"

    /** 账户名：同类型下只需要一个，固定值便于排查 */
    const val ACCOUNT_NAME = "guard"

    /**
     * 同步锚点权威。
     *
     * 借 `settings` 而不是自定义 ContentProvider：自定义 provider 会多一个进程/组件，
     * 还要额外声明 authorities，反而给 ROM 的「后台自启」判定多一个把柄。
     */
    const val AUTHORITY = "settings"

    /** 周期同步间隔：300 秒 */
    const val SYNC_INTERVAL_S = 300L

    /** 注册节流：10 分钟内不重复跑账号 IPC */
    private const val ENSURE_GAP_MS = 10 * 60_000L

    @Volatile
    private var lastEnsureAt = 0L

    @Volatile
    private var ensuring = false

    fun account(): Account = Account(ACCOUNT_NAME, ACCOUNT_TYPE)

    // ------------------------------------------------------------ 设备所有者授权前准备

    private const val PREFS = "guard_sync"
    private const val KEY_PAUSED = "owner_prep_paused"

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * `dpm set-device-owner` 有一个硬性前置：设备上不允许存在任何账户。
     *
     * 而本应用为了同步自愈通道，自己登记了 `guard / com.kmika.tvquiz` 账户 ——
     * 它会让授权命令直接报 "there are already some accounts on the device"。
     *
     * 这里做两件事：
     * 1. 写暂停标记，保证授权前后台线程不会又把账户加回来；
     * 2. 关同步并移除该账户（只动本应用自己的账户，不碰用户其它账户）。
     *
     * @return true 表示账户已不存在（或本来就没有），可以执行授权命令。
     */
    fun pauseForOwnerSetup(ctx: Context): Boolean {
        prefs(ctx).edit().putBoolean(KEY_PAUSED, true).apply()
        val app = ctx.applicationContext
        val am = AccountManager.get(app)
        val acc = account()
        return try {
            val existed = am.getAccountsByType(ACCOUNT_TYPE).any { it.name == ACCOUNT_NAME }
            if (!existed) return true
            try {
                ContentResolver.removePeriodicSync(acc, AUTHORITY, Bundle.EMPTY)
                ContentResolver.setSyncAutomatically(acc, AUTHORITY, false)
            } catch (t: Throwable) {
                Log.w(TAG, "关闭同步失败: ${t.message}")
            }
            am.removeAccountExplicitly(acc)
        } catch (t: Throwable) {
            Log.w(TAG, "移除同步账户失败: ${t.message}")
            false
        }
    }

    /** 账户是否已登记（设置页/排查用，注意会走一次 IPC） */
    fun accountExists(ctx: Context): Boolean = try {
        AccountManager.get(ctx.applicationContext)
            .getAccountsByType(ACCOUNT_TYPE)
            .any { it.name == ACCOUNT_NAME }
    } catch (t: Throwable) {
        false
    }

    /**
     * 幂等登记账户 + 周期同步。**内部自行切后台线程**，主线程可以放心调。
     */
    fun ensure(ctx: Context, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force) {
            if (ensuring) return
            if (lastEnsureAt > 0L && now - lastEnsureAt < ENSURE_GAP_MS) return
        }
        ensuring = true
        lastEnsureAt = now
        val app = ctx.applicationContext
        Thread({
            try {
                doEnsure(app)
            } catch (t: Throwable) {
                Log.w(TAG, "同步通道登记失败: ${t.message}")
                // 失败也留日志，方便真机排查是哪一步被 ROM 拒了
                RunLog.add("同步", "同步通道登记失败：${t.javaClass.simpleName} ${t.message}")
            } finally {
                ensuring = false
            }
        }, "guard-sync-setup").start()
    }

    private fun doEnsure(ctx: Context) {
        val p = prefs(ctx)
        if (p.getBoolean(KEY_PAUSED, false)) {
            // 授权还没完成：千万别把账户加回来，否则 set-device-owner 会一直失败
            if (!KioskLock.isDeviceOwner(ctx)) {
                Log.i(TAG, "设备所有者授权前已暂停账户登记")
                return
            }
            // 已经是 device owner 了，恢复同步通道（此时再登记账户不受限制）
            p.edit().putBoolean(KEY_PAUSED, false).apply()
            RunLog.add("同步", "已成为设备所有者，恢复同步账户登记")
        }
        val am = AccountManager.get(ctx)
        val acc = account()
        val existed = am.getAccountsByType(ACCOUNT_TYPE).any { it.name == ACCOUNT_NAME }
        if (!existed) {
            val ok = am.addAccountExplicitly(acc, null, null)
            RunLog.add("同步", if (ok) "已登记系统账户 $ACCOUNT_NAME（$ACCOUNT_TYPE）" else "登记系统账户失败")
        }

        // 标记为可同步 + 打开自动同步：部分 ROM 关掉全局自动同步后周期任务会停
        try {
            ContentResolver.setIsSyncable(acc, AUTHORITY, 1)
            ContentResolver.setSyncAutomatically(acc, AUTHORITY, true)
        } catch (t: Throwable) {
            Log.w(TAG, "设置可同步失败: ${t.message}")
        }

        // 周期同步：系统到点会 bind 本应用的 SyncAdapter
        try {
            ContentResolver.addPeriodicSync(acc, AUTHORITY, Bundle.EMPTY, SYNC_INTERVAL_S)
        } catch (t: Throwable) {
            Log.w(TAG, "登记周期同步失败: ${t.message}")
            RunLog.add("同步", "登记周期同步失败：${t.message}")
        }

        if (!existed) {
            // 首次登记立刻触发一次，验证通道可用（也顺手把守护拉起来）
            try {
                ContentResolver.requestSync(acc, AUTHORITY, Bundle.EMPTY)
            } catch (t: Throwable) {
                Log.w(TAG, "首次触发同步失败: ${t.message}")
            }
        }
    }
}
