package com.kmika.tvquiz.core

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 运行日志（真机排查用）。
 *
 * 为什么需要它：电视端 adb 不方便，出问题只能靠家长在设置页看一眼。
 * 这里把守护链路的关键节点（服务起停、计时、到点、弹窗成败、心跳自愈）
 * 以环形文件方式落盘，最多保留 [MAX_BYTES]，设置页直接读取展示。
 *
 * 开关：默认关闭（Settings.runLogEnabled）。
 * 关着的时候不写文件、不生成文件，初始化时还会把历史日志删掉，
 * 避免盒子/电视长期运行把存储吃掉。需要排查时在家长设置 → 日志 里打开。
 */
object RunLog {

    private const val MAX_BYTES = 128 * 1024
    private const val FILE_NAME = "run.log"
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)

    private var file: File? = null

    /** 开关读取失败（Settings 未初始化）时按关闭处理，宁可少写也不出错 */
    private fun enabled(): Boolean = try {
        Settings.runLogEnabled
    } catch (t: Throwable) {
        false
    }

    @Synchronized
    fun init(ctx: Context) {
        if (file == null) file = File(ctx.filesDir, FILE_NAME)
        // 开关关着：顺手清掉历史日志，别让旧文件继续占空间
        if (!enabled()) deleteFile()
    }

    @Synchronized
    fun add(tag: String, msg: String) {
        if (!enabled()) return
        val f = file ?: return
        try {
            if (f.length() > MAX_BYTES) {
                val tail = f.readText().takeLast(MAX_BYTES / 2)
                f.writeText("…（更早日志已截断）\n")
                f.appendText(tail)
            }
            f.appendText("${fmt.format(Date())} [$tag] $msg\n")
        } catch (t: Throwable) {
            // 日志写失败绝不能影响守护主流程
        }
    }

    fun recent(lines: Int = 12): String {
        if (!enabled()) return "（运行日志已关闭，可在上方开关打开后再排查）"
        val f = file ?: return "（日志未初始化）"
        return try {
            if (!f.exists()) return "（暂无日志）"
            f.readLines().takeLast(lines).joinToString("\n")
        } catch (t: Throwable) {
            "（日志读取失败：${t.message}）"
        }
    }

    fun clear() {
        deleteFile()
    }

    @Synchronized
    private fun deleteFile() {
        try {
            file?.takeIf { it.exists() }?.delete()
        } catch (t: Throwable) {
        }
    }
}
