package com.kmika.tvquiz.core

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as SysSettings
import android.util.Log
import com.kmika.tvquiz.BuildConfig
import com.kmika.tvquiz.service.SettingsGuard
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * APK 自更新（Gitee 仓库当分发源，零后端）。
 *
 * 链路：
 *   Gitee raw 上的 update/version.json  ← 发布脚本生成
 *        ↓ 本类检查 versionCode
 *   下载 apk 到 filesDir/update/  → SHA-256 校验 → ApkProvider → 系统安装器
 *
 * 设计要点：
 * - 客户端只硬编码**一个**清单地址 [MANIFEST_URL]，APK 真实地址写在清单里，
 *   以后换 OSS / Releases / 别的仓库，改清单即可，不用重新发版；
 * - 清单请求带随机参数绕开 CDN 缓存，避免刚发布就读到旧清单；
 * - 下载走临时文件 + 校验 + 改名，半包不会污染正式文件；
 * - 已下好的同版本文件直接复用，重试不用重新拉；
 * - 安装前检查「未知来源」权限，未开则跳到系统开关页。
 *
 * 注意：本工程不能用静默安装（需系统签名 / Device Owner），安装必须由家长在
 * 系统安装器上点确认。
 */
object UpdateManager {

    private const val TAG = "UpdateManager"
    private const val UA = "TvQuiz-Updater/1.0 (Android)"

    /** 更新清单地址。换分发位置只改这一行。 */
    const val MANIFEST_URL = "https://gitee.com/guhaizhou/tvquiz/raw/master/update/version.json"

    /** 自动检查的最小间隔（6 小时），避免频繁打扰与触发 Gitee 限流 */
    private const val AUTO_CHECK_GAP_MS = 6 * 3600 * 1000L

    private val main = Handler(Looper.getMainLooper())

    /** 清单内容 */
    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val sha256: String,
        val sizeBytes: Long,
        val changelog: String,
        val force: Boolean
    )

    sealed class Result {
        data class Newer(val info: UpdateInfo) : Result()
        object Latest : Result()
        data class Failed(val message: String) : Result()
    }

    /** 最近一次检查到的新版本（进程内缓存，状态页直接读它显示） */
    @Volatile
    var pending: UpdateInfo? = null
        private set

    @Volatile
    var downloading: Boolean = false
        private set

    val currentVersionName: String get() = BuildConfig.VERSION_NAME
    val currentVersionCode: Int get() = BuildConfig.VERSION_CODE

    // ---------------------------------------------------------------- 检查

    /**
     * 检查更新。[force] = true 时忽略 6 小时间隔（家长手动点「检查更新」）。
     * 回调一律切回主线程。
     */
    fun check(force: Boolean = false, done: (Result) -> Unit) {
        Thread {
            val result = try {
                doCheck(force)
            } catch (t: Throwable) {
                Log.w(TAG, "检查更新异常", t)
                Result.Failed(t.message ?: "网络异常")
            }
            if (result is Result.Newer) pending = result.info
            main.post { done(result) }
        }.start()
    }

    private fun doCheck(force: Boolean): Result {
        val now = System.currentTimeMillis()
        if (!force) {
            val last = Settings.updateLastCheck
            if (last > 0 && now - last in 1..AUTO_CHECK_GAP_MS) {
                // 期限内不重复请求，直接返回已知结论
                return pending?.let { Result.Newer(it) } ?: Result.Latest
            }
        }
        Settings.updateLastCheck = now

        val url = withCacheBuster(MANIFEST_URL)
        val text = httpGetText(url)
            ?: return Result.Failed("拿不到更新清单（$lastNetError），请检查电视网络")
        val json = try {
            JSONObject(text)
        } catch (t: Throwable) {
            Log.w(TAG, "清单不是合法 JSON", t)
            return Result.Failed("更新清单格式异常")
        }

        val remoteCode = json.optInt("versionCode", 0)
        val remoteName = json.optString("versionName", "").ifBlank { "未知版本" }
        val apkUrl = resolveUrl(MANIFEST_URL, json.optString("apkUrl"))
        if (remoteCode <= 0 || apkUrl.isBlank()) return Result.Failed("更新清单缺少必要字段")

        if (remoteCode <= BuildConfig.VERSION_CODE) {
            pending = null
            return Result.Latest
        }

        return Result.Newer(
            UpdateInfo(
                versionCode = remoteCode,
                versionName = remoteName,
                apkUrl = apkUrl,
                sha256 = json.optString("sha256").trim().lowercase(),
                sizeBytes = json.optLong("size", 0L),
                changelog = json.optString("changelog").trim(),
                force = json.optBoolean("force", false)
            )
        )
    }

    // ---------------------------------------------------------------- 下载安装

    /**
     * 后台下载并在主线程启动系统安装器（传 Activity 或 Application 上下文都可以）。
     *
     * @param onProgress 0~100，未知总长时给 -1
     * @param onState    状态文案（下载中 / 校验中 / 需要开权限 / 失败原因）
     */
    fun downloadAndInstall(
        ctx: Context,
        info: UpdateInfo,
        onProgress: (Int) -> Unit,
        onState: (String) -> Unit
    ) {
        if (downloading) {
            onState("正在下载，请稍候")
            return
        }
        if (!ensureInstallPermission(ctx, onState)) return
        // 没有校验值的包一律不自动装：version.json 缺 sha256 时若直接信任，
        // 等于把「装什么」全交给网络，被换包也无从发现。宁可让家长手动更新。
        if (info.sha256.isBlank()) {
            RunLog.add("Update", "version.json 缺少 sha256 校验值，已拒绝自动安装")
            onState("安装包缺少校验信息，请到官网手动更新")
            return
        }

        val dir = File(ctx.filesDir, ApkProvider.UPDATE_DIR).apply { mkdirs() }
        val target = File(dir, "tvquiz-${info.versionCode}.apk")

        // 已经下好的（校验通过）直接用，避免重复拉 6MB
        if (target.exists() && target.length() > 0 && sha256Of(target) == info.sha256) {
            install(ctx, target, onState)
            return
        }

        downloading = true
        Thread {
            val tmp = File(dir, "${target.name}.part")
            var ok = false
            try {
                // 电视网络抖动很常见：失败后重试一次再报错，别让家长手点两遍
                ok = downloadWithRetry(info, tmp) { done, total ->
                    val pct = if (total > 0) (done * 100 / total).toInt() else -1
                    main.post { onProgress(pct) }
                }
                if (!ok) {
                    val reason = lastNetError
                    RunLog.add("Update", "下载失败：$reason（url=${info.apkUrl}，已重试 1 次）")
                    main.post { onState("下载失败：$reason（已重试 1 次）") }
                } else if (sha256Of(tmp) != info.sha256) {
                    Log.w(TAG, "SHA-256 不一致 expect=${info.sha256} actual=${sha256Of(tmp)}")
                    ok = false
                    RunLog.add("Update", "安装包 SHA-256 校验失败，已丢弃临时文件")
                    main.post { onState("安装包校验失败（文件不完整或源被替换），请稍后再试") }
                }
                if (ok) {
                    if (target.exists()) target.delete()
                    ok = tmp.renameTo(target)
                    if (!ok) main.post { onState("安装包写入失败，请检查电视存储空间") }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "下载失败", t)
                ok = false
                main.post { onState("下载失败：${describe(t)}") }
            } finally {
                downloading = false
                if (!ok) tmp.delete()
            }
            if (ok) main.post { install(ctx, target, onState) }
        }.start()
    }

    /** 下载失败自动重试一次（消费类网络下偶发断流很常见） */
    private fun downloadWithRetry(
        info: UpdateInfo,
        dest: File,
        onProgress: (Long, Long) -> Unit
    ): Boolean {
        var attempt = 0
        while (attempt < 2) {
            if (httpDownload(info.apkUrl, dest, onProgress)) return true
            attempt++
            Log.w(TAG, "第 $attempt 次下载失败：$lastNetError")
            try {
                dest.delete()
                Thread.sleep(800)
            } catch (ignored: Throwable) {
            }
        }
        return false
    }

    /** 安装权限（Android 8.0+ 的「安装未知应用」）。未开则跳系统开关页。 */
    private fun ensureInstallPermission(ctx: Context, onState: (String) -> Unit): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        if (ctx.packageManager.canRequestPackageInstalls()) return true

        onState("请先允许「安装未知应用」，开启后回到本页再点一次")
        // 这一跳会进系统设置（未知应用来源页，失败退回应用详情页），先开一次放行窗口，
        // 否则家长会被系统设置拦截直接拉回设置界面
        SettingsGuard.grantEntry("安装未知应用")
        ExternalUi.hold()
        return try {
            ctx.startActivity(
                Intent(
                    SysSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${ctx.packageName}")
                )
            )
            false
        } catch (t: Throwable) {
            // 部分 TV 定制系统没有这个页面，退回应用详情页
            try {
                ctx.startActivity(
                    Intent(
                        SysSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${ctx.packageName}")
                    )
                )
            } catch (ignored: Throwable) {
            }
            false
        }
    }

    /**
     * 拉起系统安装器（家长在 TV 上点「安装」确认，无法静默）。
     *
     * 电视 ROM 的安装器入口五花八门：有的只认 ACTION_VIEW + content://，
     * 有的只认 ACTION_INSTALL_PACKAGE。这里按顺序试，并把「到底哪一步失败」
     * 写清楚，避免家长只看到一个笼统的「无法拉起安装器」。
     */
    private fun install(ctx: Context, file: File, onState: (String) -> Unit) {
        // 下面要拉起系统安装器（可能先跳「安装未知应用」系统页）：
        // 先申请外部界面豁免，否则 Lock Task 会把安装器挡掉，守护也会把答题页盖上来。
        ExternalUi.hold()
        if (!ensureInstallPermission(ctx, onState)) return
        if (!file.exists() || file.length() <= 0) {
            onState("安装包不存在或不完整，请重新下载")
            return
        }
        val uri = ApkProvider.uriFor(ctx.packageName, file)
        // 电视 ROM 上的安装器入口不统一，四种常见挂法逐个试。
        // 顺序按「命中率从高到低」排：VIEW+MIME 最多，INSTALL_PACKAGE 兜老 ROM。
        val candidates = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, ApkProvider.MIME_APK),
            Intent(Intent.ACTION_INSTALL_PACKAGE).setData(uri),
            Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, ApkProvider.MIME_APK),
            Intent(Intent.ACTION_VIEW).setData(uri)
        )
        val reasons = ArrayList<String>()
        for (base in candidates) {
            val intent = Intent(base).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val action = intent.action ?: "?"
            // 查询结果只作诊断，绝不用来提前放弃：
            // Android 11+ 未在清单声明 <queries> 时这里必然为空，
            // 但系统解析 intent 走的是另一条路径，空列表不代表拉不起来。
            val visible = try {
                ctx.packageManager.queryIntentActivities(intent, 0).isNotEmpty()
            } catch (ignored: Throwable) {
                false
            }
            try {
                ctx.startActivity(intent)
                RunLog.add("Update", "已交给系统安装器（$action，安装器可见=$visible）")
                onState("已交给系统安装器，请在电视上点「安装」")
                return
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "拉起安装器失败 $action", e)
                reasons.add("$action: 系统里没有对应安装器（可见=$visible）")
            } catch (t: Throwable) {
                Log.w(TAG, "拉起安装器失败 $action", t)
                reasons.add("$action: " + describe(t))
            }
        }
        val detail = reasons.joinToString("；")
        Log.w(TAG, "没有可用安装器：$detail")
        RunLog.add("Update", "拉起安装器失败：$detail")
        onState(
            "无法拉起安装器（$detail）。" +
                "请先到 设置 → 应用 → 允许安装未知应用 中为本应用打开开关再重试；" +
                "仍不行可在电视上手动安装：${file.absolutePath}"
        )
    }

    /** 已下载且校验通过的安装包（设置页重进时可直接安装） */
    fun downloadedApk(info: UpdateInfo, ctx: Context): File? {
        val f = File(File(ctx.filesDir, ApkProvider.UPDATE_DIR), "tvquiz-${info.versionCode}.apk")
        return if (f.exists() && f.length() > 0) f else null
    }

    // ---------------------------------------------------------------- 网络

    /** 最近一次网络失败的可读原因（给家长看，不要再只说「检查电视网络」） */
    @Volatile
    private var lastNetError: String = "未知错误"

    /**
     * 打开连接并**手动**跟随 3xx 重定向。
     *
     * 为什么要手动：Gitee 的 raw 地址会 302 跳到 raw.giteeusercontent.com，
     * 部分电视 ROM 的 HttpURLConnection 在自动跟随时会丢 UA、或把跨域跳转
     * 直接判成失败，表现就是「清单能拉到、安装包拉不下来」。手动跟随每一跳
     * 都重新挂上 UA，并把 HTTP 码带进错误文案，真机上一眼能看出断在哪。
     */
    private fun open(url: String, connectTimeout: Int, readTimeout: Int): HttpURLConnection {
        var target = URL(url)
        var hop = 0
        while (true) {
            val conn = (target.openConnection() as HttpURLConnection).apply {
                this.connectTimeout = connectTimeout
                this.readTimeout = readTimeout
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank() || hop++ >= 5) throw IOException("重定向异常 HTTP $code")
                target = URL(target, loc)
                continue
            }
            if (code != 200) {
                conn.disconnect()
                throw IOException("HTTP $code")
            }
            return conn
        }
    }

    /** 把网络异常翻译成家长能看懂的一句话 */
    private fun describe(t: Throwable): String = when (t) {
        is java.net.SocketTimeoutException -> "连接超时"
        is java.net.UnknownHostException -> "域名解析失败（DNS）"
        is javax.net.ssl.SSLException -> "HTTPS 握手失败（老电视证书不兼容）"
        is java.io.IOException -> t.message ?: "网络错误"
        else -> (t.message ?: t.javaClass.simpleName)
    }

    private fun httpGetText(url: String): String? = try {
        open(url, 15000, 20000).inputStream.bufferedReader().use { it.readText() }
    } catch (t: Throwable) {
        lastNetError = describe(t)
        Log.w(TAG, "清单请求失败 $url: ${t.message}")
        null
    }

    /** 流式下载，边下边回进度；返回 false 表示中断（原因写进 lastNetError） */
    private fun httpDownload(url: String, dest: File, onProgress: (Long, Long) -> Unit): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(url, 15000, 60000)
            // contentLengthLong 是 API 24 才有的；APK 体积远小于 2GB，
            // 用 API 1 起就有的 contentLength 转 Long 完全够用，也不会在老电视上崩。
            val total = conn.contentLength.toLong().coerceAtLeast(0L)
            var done = 0L
            FileOutputStream(dest).use { fos ->
                conn.inputStream.use { ins ->
                    val buf = ByteArray(64 * 1024)
                    var lastPct = -1
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        fos.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else -1
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(done, total)
                        }
                    }
                }
                fos.flush()
                fos.fd.sync()
            }
            if (total > 0 && done != total) {
                lastNetError = "下载不完整（$done/$total 字节）"
                false
            } else {
                true
            }
        } catch (t: Throwable) {
            lastNetError = describe(t)
            Log.w(TAG, "APK 下载异常: ${t.message}")
            false
        } finally {
            try {
                conn?.disconnect()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun withCacheBuster(url: String): String {
        val sep = if (url.contains('?')) '&' else '?'
        return "$url${sep}t=${System.currentTimeMillis()}"
    }

    private fun resolveUrl(base: String, maybeRelative: String): String {
        val u = maybeRelative.trim()
        if (u.isBlank()) return ""
        if (u.startsWith("http://") || u.startsWith("https://")) return u
        return try {
            URL(URL(base), u).toString()
        } catch (t: Throwable) {
            ""
        }
    }

    fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val sb = StringBuilder()
        for (b in md.digest()) sb.append(String.format("%02x", b))
        return sb.toString()
    }
}
