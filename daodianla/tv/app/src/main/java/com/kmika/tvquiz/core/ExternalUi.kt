package com.kmika.tvquiz.core

import android.os.SystemClock
import android.util.Log

/**
 * 外部界面豁免。
 *
 * 设备所有者 + Lock Task 生效时，系统会禁止本应用之外的一切界面：
 * 系统设置、安装器、浏览器都会被直接挡掉，或者被守护服务重新弹出来的答题页盖住，
 * 家长看到的现象就是「点了没反应」。
 *
 * 家长主动跳出去之前调用 [hold]，在 [hold] 有效期内：
 *  - [KioskLock.enter] 不上锁；
 *  - 守护服务的 tick 不弹题、不拉回。
 *
 * 标记只存在内存里：进程被杀就自然失效，不会出现「关不掉」的僵尸豁免。
 */
object ExternalUi {
    private const val TAG = "ExternalUi"
    private const val DEFAULT_HOLD_MS = 180_000L

    @Volatile
    private var until = 0L

    /** 申请一段豁免窗口（默认 3 分钟，足够家长改设置/装更新） */
    fun hold(ms: Long = DEFAULT_HOLD_MS) {
        until = SystemClock.elapsedRealtime() + ms
        Log.i(TAG, "外部界面豁免 ${ms}ms")
    }

    fun release() {
        until = 0L
    }

    fun isHeld(): Boolean = SystemClock.elapsedRealtime() < until

    fun remainingMs(): Long = (until - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
}
