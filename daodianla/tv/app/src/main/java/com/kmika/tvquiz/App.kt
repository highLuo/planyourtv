package com.kmika.tvquiz

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.kmika.tvquiz.core.IconHider
import com.kmika.tvquiz.core.PinStore
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings
import com.kmika.tvquiz.core.StateStore
import com.kmika.tvquiz.core.UpdateManager
import com.kmika.tvquiz.data.QuestionBank
import com.kmika.tvquiz.service.GuardJobService
import com.kmika.tvquiz.service.GuardKeeper
import com.kmika.tvquiz.service.GuardRepair
import com.kmika.tvquiz.service.GuardService
import com.kmika.tvquiz.service.PermissionHealer

class App : Application() {

    override fun onCreate() {
        val t0 = SystemClock.elapsedRealtime()
        super.onCreate()
        instance = this
        Settings.init(this)
        // PIN 升级为 PBKDF2 存储后，需要提前拿到 prefs（校验在后台线程，不能在这里算哈希）
        PinStore.init(this)
        // 家长会话只活在本进程的存活期内：进程每次重新起来（重启 / 被 ROM 杀掉 /
        // 覆盖安装）都必须重新验证 PIN。这里清一次，配合 PinStore 的双时钟校验兜住
        // 「重启后 elapsedRealtime 归零、旧会话看起来还没过期」这个口子。
        PinStore.clearParentSession(this)
        StateStore.init(this)
        // 题库改成后台线程解析：7.2MB / 18000 题不能在主线程同步读完
        QuestionBank.init(this)
        RunLog.init(this)

        // 校准桌面图标状态：家长选过「隐藏图标」后，覆盖安装 / 系统重置回默认值
        // 也要继续隐藏，不能因为升级一次图标又冒出来
        // 1.0.18：隐藏图标功能已移除，升级后无条件把桌面图标放回来
        IconHider.forceRestore(this)

        // 只要进程活着，就保证有一颗心跳闹钟在排队：
        // 电视 ROM 回收前台服务后，靠它把守护拉回来
        if (Settings.enabled) {
            GuardKeeper.schedule(this)
            // 第三条兜底：JobScheduler 持久任务（不依赖 ROM 是否派发开机广播）
            GuardJobService.schedule(this)
        }

        // onCreate 实际耗时必须在离开主线程逻辑时就取，不能等 2 秒后再算（会把延迟算进去）
        val onCreateCost = SystemClock.elapsedRealtime() - t0

        // 进程自愈：系统把本进程拉起来（心跳闹钟 / 任务 / JobService / 更新包安装）时，
        // 不一定走任何 Activity 或 Service 的启动逻辑，守护可能就这么「半死」着。
        // 这里补一刀：守护开关开着但服务没在跑，就主动拉起 + 续期心跳。
        if (Settings.enabled) {
            val ctx = this
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    if (Settings.enabled && !GuardService.isRunning) {
                        RunLog.add("App", "进程自愈：守护开关开着但服务未运行，主动拉起")
                        GuardService.start(ctx)
                    }
                    GuardKeeper.schedule(ctx)
                    GuardJobService.schedule(ctx)
                    // 幂等自愈总闸：账户+同步适配器登记（只做一次）+ 无障碍串补回 + 拉起守护。
                    // 放在 2s 之后，避开 onCreate 的启动压力
                    GuardRepair.ensureAndHeal(ctx, "进程启动")

                    // 自启诊断：本次开机至今没收到开机广播，就无法保证守护能被拉起来
                    val rxThisBoot = Settings.lastBootBroadcastAt >= bootStartedAt()
                    val upMinutes = SystemClock.elapsedRealtime() / 60000L
                    if (!rxThisBoot) {
                        RunLog.add(
                            "自启",
                            "本次开机尚未收到任何开机广播（已开机 ${upMinutes} 分钟）。" +
                                "Android 正常应派发 BOOT_COMPLETED，疑似被系统自启动管理拦截；" +
                                "建议放开系统自启动 + 开启「无障碍守护通道」"
                        )
                    }
                } catch (t: Throwable) {
                    RunLog.add("App", "进程自愈失败：${t.message}")
                }
                // onCreate 耗时（题库已改为后台加载，这里应远小于 200ms）
                RunLog.add("App", "Application.onCreate 耗时 ${onCreateCost}ms（题库后台加载中）")
            }, 2000L)
        } else {
            Handler(Looper.getMainLooper()).postDelayed({
                RunLog.add("App", "Application.onCreate 耗时 ${onCreateCost}ms（守护开关关闭）")
            }, 2000L)
        }

        // 权限自动化：通知监听复活通道也能由程序自己写回系统列表（前提是已持 WRITE_SECURE_SETTINGS）。
        // 这里不看守护开关——权限是装机后的一次性配置，跟守护开没开无关；
        // 未授权时 hasWriteSecureSettings() 为 false，方法内部直接静默返回，不打扰任何人。
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                PermissionHealer.ensureNotificationListener(this, "进程启动")
            } catch (t: Throwable) {
                android.util.Log.w("App", "启动补写通知监听失败: ${t.message}")
            }
        }, 3_000L)

        // 启动时静默查一次新版本（6 小时内不重复请求）。
        // 查到先只记在内存里，不打断孩子看电视；家长进设置页「状态」就能看到红字提示。
        if (Settings.updateAutoCheck) {
            UpdateManager.check(force = false) { result ->
                if (result is UpdateManager.Result.Newer) {
                    RunLog.add("Update", "发现新版本 v${result.info.versionName}，可在家长设置 → 状态 里更新")
                }
            }
        }
    }

    companion object {
        lateinit var instance: App
            private set

        /**
         * 本次开机的时刻（wall-clock 毫秒）。
         *
         * 用「当前时间 - 开机后运行时长」反推，用来判断某条记录（比如开机广播）
         * 是否发生在本次开机之后 —— 这是区分「ROM 这次没派发广播」和
         * 「上个月收到过广播」的唯一办法。
         */
        fun bootStartedAt(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()
    }
}
