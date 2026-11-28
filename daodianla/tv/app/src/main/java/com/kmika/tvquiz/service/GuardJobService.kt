package com.kmika.tvquiz.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings

/**
 * 第三条自启兜底：JobScheduler 持久任务。
 *
 * ## 为什么还需要它
 *
 * 前两条通道都依赖「系统愿意派发广播」：
 * 1. BootReceiver —— 依赖 ROM 派发 BOOT_COMPLETED / QUICKBOOT_POWERON；
 * 2. GuardKeeper 闹钟 —— 依赖进程还在、闹钟没被清掉。
 *
 * 国产电视 ROM（含腾讯OS）常见两种杀手：开机广播被「自启动管理」直接拦掉；
 * 或者断电重上电时进程和闹钟一起清空。`setPersisted(true)` 的 Job 由系统
 * job scheduler 记账，**过重启依然存在**，不需要任何开机广播即可被派发，
 * 也不受应用自启动白名单影响，是这三条里最不依赖 ROM 善意的一条。
 *
 * 周期 15 分钟是 JobScheduler 允许的最小值（API 24+ 强制 >= 15min），
 * 成本可控；真正秒级恢复仍靠闹钟心跳，这里只做「底线兜底」。
 */
class GuardJobService : JobService() {

    companion object {
        private const val TAG = "GuardJob"

        /** 固定 id：同一个 Job 重复 schedule 只会覆盖，不会堆一堆 */
        private const val JOB_ID = 0x7102

        /** 15 分钟，JobScheduler 的最小周期 */
        private const val INTERVAL_MS = 15 * 60 * 1000L

        /** 允许在 Doze / 待机下延迟执行，但不能无限拖 */
        private const val FLEX_MS = 5 * 60 * 1000L

        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            try {
                // 已经排过就不重排，避免反复覆盖把首次执行时间越推越远
                if (isScheduled(js)) return
                val builder = JobInfo.Builder(JOB_ID, ComponentName(ctx, GuardJobService::class.java))
                    .setPersisted(true)
                    .setRequiresDeviceIdle(false)
                    .setRequiresCharging(false)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                    // 带 flex 的 setPeriodic 是 API 24 起才有
                    builder.setPeriodic(INTERVAL_MS, FLEX_MS)
                } else {
                    // API 22 / 23 只有单参版本（21 起），走它即可，周期语义一致
                    @Suppress("DEPRECATION")
                    builder.setPeriodic(INTERVAL_MS)
                }
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    // setImportantWhileForeground 是 API 28 起才有；低版本不加也能跑
                    builder.setImportantWhileForeground(false)
                }
                val result = js.schedule(builder.build())
                if (result == JobScheduler.RESULT_SUCCESS) {
                    Log.i(TAG, "持久 Job 已排入")
                } else {
                    Log.w(TAG, "持久 Job 排入失败 result=$result")
                    RunLog.add("Job", "持久任务排入失败（result=$result）")
                }
            } catch (t: Throwable) {
                // API 21 上极少数 ROM 的 job scheduler 会直接抛，兜住即可，不影响其他通道
                Log.e(TAG, "持久 Job 调度异常：${t.message}")
                RunLog.add("Job", "持久任务调度异常：${t.message}")
            }
        }

        private fun isScheduled(js: JobScheduler): Boolean = try {
            js.allPendingJobs.any { it.id == JOB_ID }
        } catch (t: Throwable) {
            false
        }

        fun cancel(ctx: Context) {
            val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            try {
                js.cancel(JOB_ID)
            } catch (t: Throwable) {
            }
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        RunLog.init(this)
        // 和 HeartbeatReceiver 共用同一套自检逻辑：服务不在就拉起、tick 僵了就续期
        val running = GuardService.isRunning
        val stale = GuardKeeper.isStale(this)
        RunLog.add("Job", "持久任务触发：running=$running stale=$stale")
        try {
            GuardKeeper.selfHeal(this, "持久任务")
        } catch (t: Throwable) {
            RunLog.add("Job", "自检异常：${t.message}")
        }
        // 工作已在主线程内同步完成，无需保留唤醒锁
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        // 返回 true：被系统提前打断时希望重新排期，兜底任务要尽量别丢
        return Settings.enabled
    }
}
