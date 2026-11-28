package com.jay.kidguard.core;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;
import android.util.Log;

/**
 * JobScheduler 周期兜底：每 15 分钟尝试拉起守护服务并校准宵禁闹钟。
 *
 * persisted=true 使重启后任务仍在（配合 BootReceiver 双保险）。
 * 边界（如实）：Force Stop 后 JobScheduler 也会被冻结，需等系统事件解冻；
 * 本任务是「尽量恢复」而非「绝对杀不掉」。
 */
public class GuardResurrectJob extends JobService {

    public static final int JOB_ID = 900408;

    public static void schedule(Context c) {
        android.app.job.JobScheduler js =
                (android.app.job.JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        for (android.app.job.JobInfo info : js.getAllPendingJobs()) {
            if (info.getId() == JOB_ID) return;   // 已排则不动，避免重复
        }
        android.app.job.JobInfo info = new android.app.job.JobInfo.Builder(JOB_ID,
                new android.content.ComponentName(c, GuardResurrectJob.class))
                .setPeriodic(DeviceGuardPolicy.jobIntervalMs())
                .setPersisted(true)
                .setRequiresCharging(false)
                .setRequiredNetworkType(android.app.job.JobInfo.NETWORK_TYPE_NONE)
                .build();
        js.schedule(info);
        Log.i("GuardJob", "AUDIT RESURRECT_JOB_SCHEDULED");
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        Log.i("GuardJob", "AUDIT " + DeviceGuardPolicy.auditTag(DeviceGuardPolicy.HealEvent.JOB_PERIODIC));
        GuardForegroundService.start(this);
        CurfewAlarm.scheduleNext(this);
        jobFinished(params, false);
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) { return true; }
}
