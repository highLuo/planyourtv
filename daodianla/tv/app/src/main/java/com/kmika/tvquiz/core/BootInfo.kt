package com.kmika.tvquiz.core

import android.util.Log
import com.kmika.tvquiz.App

/**
 * 开机次数读取，用于识别「系统时间被回拨」与「是否发生过重启」。
 */
object BootInfo {

    private const val TAG = "BootInfo"

    fun count(): Int = try {
        // Settings.Global.BOOT_COUNT 是 API 24 才加入的字段。低版本（Android 5.1.1）
        // 常量本身会被内联成 "boot_count"，但老 ROM 里没有这个设置项，
        // 直接读会得到默认值 -1，语义上等同于「不支持」，正好符合调用方的判断。
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            android.provider.Settings.Global.getInt(
                App.instance.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT,
                -1
            )
        } else {
            -1
        }
    } catch (t: Throwable) {
        Log.d(TAG, "读取 BOOT_COUNT 失败: ${t.message}")
        -1
    }
}
