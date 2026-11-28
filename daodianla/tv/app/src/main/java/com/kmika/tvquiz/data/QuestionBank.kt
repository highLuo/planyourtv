package com.kmika.tvquiz.data

import android.content.Context
import android.os.SystemClock
import android.util.JsonReader
import android.util.JsonToken
import android.util.Log
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.Settings
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 题库仓库。
 *
 * 加载优先级：远程缓存（filesDir）> 内置 assets。
 * 远程更新是全量覆盖式：manifest.json 里的 version 大于本地才下载题目文件，
 * 下载后校验 md5 再原子替换，任何一步失败都保留旧题库，绝不影响可用性。
 */
object QuestionBank {

    private const val TAG = "QuestionBank"
    private const val ASSET_BUILTIN = "questions_builtin.json"
    private const val REMOTE_FILE = "questions_remote.json"

    /** 题库规格：每个年级是一套独立综合题库，题量下限用于拦截残缺的远程题库 */
    private const val MIN_GRADE_COUNT = 3000

    private val all = ArrayList<Question>(4096)
    private val index = HashMap<String, Question>(4096)
    private val buckets = HashMap<String, MutableList<Question>>()
    private val upToCache = HashMap<String, List<Question>>()
    private val rangeCache = HashMap<String, List<Question>>()

    /**
     * 题库容器锁。
     *
     * 题库改成后台线程解析后，主线程（设置页每秒刷新题数、答题页取题）与
     * 加载线程（clear + addAll 18000 条）会并发访问这几个集合，
     * 不加锁会偶发 ConcurrentModificationException / 索引越界。
     */
    private val lock = Any()

    /** 题库是否已可用（解析完成，无论成功与否） */
    @Volatile
    private var loaded = false

    /** 后台加载是否已启动 */
    @Volatile
    private var loading = false

    /** 本次加载耗时（毫秒）：开机慢的机型靠它判断瓶颈在哪 */
    @Volatile
    private var loadCostMs = 0L

    /**
     * 初始化题库。**绝不在主线程解析**。
     *
     * 内置题库 7.2MB / 18000 题，在 Amlogic S905 这类老电视上同步解析要 1~2 秒。
     * 之前它挂在 Application.onCreate 上，直接把开机广播的 10 秒处理窗口吃掉一大截，
     * 加上 BroadReceiver 里还有状态读取，最终表现就是「开机后守护服务不启动」。
     * 现在改成后台线程加载，Application.onCreate 立刻返回。
     */
    fun init(ctx: Context) {
        val app = ctx.applicationContext
        if (loading || loaded) return
        loading = true
        Thread({
            val t0 = SystemClock.elapsedRealtime()
            try {
                loadLocal(app)
            } catch (t: Throwable) {
                Log.e(TAG, "题库加载失败", t)
            } finally {
                loadCostMs = SystemClock.elapsedRealtime() - t0
                // 即使加载失败也要退出「加载中」状态：否则设置页永远显示「题库加载中」，
                // 守护也会因为 isReady()==false 一直跳过出题，变成永久不弹窗。
                loaded = true
                loading = false
                RunLog.init(app)
                RunLog.add("Bank", "题库就绪 ${size()} 题，耗时 ${loadCostMs}ms")
                Log.i(TAG, "题库就绪 ${size()} 题，耗时 ${loadCostMs}ms")
                // 通知正在等待题库的界面（冷启动做题页）继续出题
                notifyReady()
            }
            // 远程题库更新同样在这个后台线程里做，不额外占主线程
            try {
                checkRemoteUpdate(app)
            } catch (t: Throwable) {
                Log.d(TAG, "远程更新跳过: ${t.message}")
            }
        }, "question-bank-loader").apply { isDaemon = true }.start()
    }

    /** 题库是否可用。调用方（出题/答题/设置页）在取题前必须先判断，否则会把「加载中」误判成「题库为空」 */
    fun isReady(): Boolean = loaded

    /** 是否仍在后台加载 */
    fun isLoading(): Boolean = loading && !loaded

    /** 就绪回调（冷启动竞态用）：解析完成后在主线程回调一次 */
    private val readyCallbacks = ArrayList<() -> Unit>()

    /**
     * 题库就绪后回调。
     *
     * 冷启动时题库要解析 18000 题（约 2 秒），这段时间做题页必须「等待」而不是收窗，
     * 否则点开应用只会闪一下就退回桌面。已就绪时立即回调（同样切回主线程）。
     */
    fun whenReady(callback: () -> Unit) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        synchronized(lock) {
            if (!loaded) {
                readyCallbacks.add { main.post(callback) }
                return
            }
        }
        main.post(callback)
    }

    private fun notifyReady() {
        val list: List<() -> Unit>
        synchronized(lock) {
            list = ArrayList(readyCallbacks)
            readyCallbacks.clear()
        }
        list.forEach { runCatching { it() } }
    }

    fun loadCostMs(): Long = loadCostMs

    fun size(): Int = synchronized(lock) { all.size }

    fun byId(id: String): Question? = synchronized(lock) { index[id] }

    fun candidates(grade: Int, subject: String): List<Question> =
        synchronized(lock) { buckets["$grade|$subject"]?.toList() ?: emptyList() }

    /**
     * 出题范围：所选年级上限及以下所有年级的某科题目。
     *
     * 家长选三年级时返回 1、2、3 年级的该科题目合集，低年级题目同样计入。
     */
    fun candidatesUpTo(maxGrade: Int, subject: String): List<Question> = synchronized(lock) {
        val key = "$maxGrade|$subject"
        upToCache[key]?.let { return it }
        val out = ArrayList<Question>()
        for (g in 1..maxGrade) buckets["$g|$subject"]?.let { out.addAll(it) }
        val fixed: List<Question> = out
        upToCache[key] = fixed
        fixed
    }

    /**
     * 出题范围：闭区间 [minGrade, maxGrade] 内某科的题目。
     *
     * 家长选「2~4 年级」时只出这三个年级的题，一年级和五六年级都不参与抽题。
     */
    fun candidatesInRange(minGrade: Int, maxGrade: Int, subject: String): List<Question> =
        synchronized(lock) {
            val low = minGrade.coerceAtLeast(1)
            val high = maxGrade.coerceAtLeast(low)
            val key = "$low-$high|$subject"
            rangeCache[key]?.let { return it }
            val out = ArrayList<Question>()
            for (g in low..high) buckets["$g|$subject"]?.let { out.addAll(it) }
            val fixed: List<Question> = out
            rangeCache[key] = fixed
            fixed
        }

    /** 区间内的题目总数（不分科目） */
    fun countInRange(minGrade: Int, maxGrade: Int): Int = synchronized(lock) {
        val low = minGrade.coerceAtLeast(1)
        val high = maxGrade.coerceAtLeast(low)
        all.count { it.grade in low..high }
    }

    /** 上限年级及以下的题目总数 */
    fun countUpTo(maxGrade: Int): Int = synchronized(lock) { all.count { it.grade <= maxGrade } }

    fun allQuestions(): List<Question> = synchronized(lock) { ArrayList(all) }

    /** 某个年级的题目总数（该年级独立成一套综合题库） */
    fun gradeCount(grade: Int): Int = synchronized(lock) { all.count { it.grade == grade } }

    fun reload(ctx: Context) = loadLocal(ctx)

    // ------------------------------------------------------------------ 加载

    private fun loadLocal(ctx: Context) {
        val list = ArrayList<Question>(4096)
        val remote = File(ctx.filesDir, REMOTE_FILE)
        if (remote.exists()) {
            FileInputStream(remote).use { ins -> parseStream(ins, list) }?.let { ver ->
                val thin = Settings.ALL_GRADES.filter { g ->
                    list.count { it.grade == g } < MIN_GRADE_COUNT
                }
                if (thin.isEmpty()) {
                    Log.i(TAG, "使用远程题库 v$ver，共 ${list.size} 题")
                    Settings.localBankVersion = ver
                    Settings.bankSource = "remote"
                    commit(list)
                    return
                }
                Log.w(TAG, "远程题库 v$ver 年级题量不足（${thin.joinToString("、")}），回退内置题库")
            } ?: Log.w(TAG, "远程题库解析失败，回退内置题库")
            list.clear()
        }
        val ver = try {
            ctx.assets.open(ASSET_BUILTIN).use { ins -> parseStream(ins, list) } ?: 0
        } catch (t: Throwable) {
            Log.e(TAG, "内置题库读取失败", t)
            0
        }
        Settings.localBankVersion = ver
        Settings.bankSource = "builtin"
        commit(list)
        Log.i(TAG, "使用内置题库 v$ver，共 ${list.size} 题")
    }

    private fun commit(list: List<Question>) {
        // 先在外面把索引/分桶算好，再一次性换进去，尽量缩短主线程被锁住的窗口
        val newIndex = HashMap<String, Question>(list.size * 2)
        val newBuckets = HashMap<String, MutableList<Question>>()
        for (q in list) {
            newIndex[q.id] = q
            newBuckets.getOrPut("${q.grade}|${q.subject}") { ArrayList() }.add(q)
        }
        synchronized(lock) {
            all.clear()
            all.addAll(list)
            index.clear()
            index.putAll(newIndex)
            buckets.clear()
            buckets.putAll(newBuckets)
            upToCache.clear()
            rangeCache.clear()
        }
        loaded = true
        Log.i(TAG, "各年级题数 " + Settings.ALL_GRADES.joinToString("、") {
            "${it}年级=${list.count { q -> q.grade == it }} 题"
        })
    }

    /**
     * 流式解析题库 JSON，逐条构造 Question。
     *
     * 之前是 readText 整包读成 String 再 new JSONObject，一个 7.5MB 的题库在
     * 48MB 堆上限的电视上要吃掉 30MB+（原串 + JSONObject 内部表 + 18000 个对象的
     * 中间数组），远程更新时实测 OOM（Failed to allocate a 10201584 byte allocation）。
     * 改用 JsonReader 按 token 推进，内存占用与题库大小无关。
     */
    private fun parseStream(input: InputStream, out: MutableList<Question>): Int? {
        return try {
            JsonReader(input.bufferedReader(Charsets.UTF_8)).use { r ->
                var version = 1
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "version" -> version = optInt(r, 1)
                        "questions" -> {
                            r.beginArray()
                            while (r.hasNext()) {
                                readQuestion(r)?.let { if (it.isUsable()) out.add(it) }
                            }
                            r.endArray()
                        }
                        else -> r.skipValue()
                    }
                }
                r.endObject()
                version
            }
        } catch (t: Throwable) {
            Log.w(TAG, "题库解析失败", t)
            null
        }
    }

    /** 逐 token 读一道题；字段缺失/类型不符时用默认值兜底，不抛异常 */
    private fun readQuestion(r: JsonReader): Question? {
        var id = ""
        var subject = ""
        var grade = 6
        var term = "上"
        var edition = "rjb-2019"
        var unit = ""
        var difficulty = 2
        var stem = ""
        var answer = -1
        var explain = ""
        var hint = ""
        var tip = ""
        val opts = ArrayList<String>(4)
        val pts = ArrayList<String>(2)
        try {
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "id" -> id = optString(r)
                    "subject" -> subject = optString(r)
                    "grade" -> grade = optInt(r, 6)
                    "term" -> term = optString(r, "上")
                    "edition" -> edition = optString(r, "rjb-2019")
                    "unit" -> unit = optString(r)
                    "difficulty" -> difficulty = optInt(r, 2)
                    "stem" -> stem = optString(r)
                    "answer" -> answer = optInt(r, -1)
                    "explain" -> explain = optString(r)
                    "hint" -> hint = optString(r)
                    "tip" -> tip = optString(r)
                    "options" -> {
                        r.beginArray()
                        while (r.hasNext()) opts.add(optString(r))
                        r.endArray()
                    }
                    "points" -> {
                        r.beginArray()
                        while (r.hasNext()) {
                            val v = optString(r).trim()
                            if (v.isNotEmpty()) pts.add(v)
                        }
                        r.endArray()
                    }
                    else -> r.skipValue()
                }
            }
            r.endObject()
        } catch (t: Throwable) {
            Log.w(TAG, "题目解析中断（已解析 题目）", t)
            return null
        }
        if (id.isBlank()) return null
        return Question(
            id = id,
            subject = subject,
            grade = grade,
            term = term,
            edition = edition,
            unit = unit,
            difficulty = difficulty,
            stem = stem,
            options = opts,
            answer = answer,
            explain = explain,
            points = pts,
            hint = hint,
            tip = tip
        )
    }

    private fun optString(r: JsonReader, def: String = ""): String = when (r.peek()) {
        JsonToken.NULL -> { r.nextNull(); def }
        JsonToken.NUMBER, JsonToken.BOOLEAN -> r.nextString()
        else -> runCatching { r.nextString() }.getOrElse { def }
    }

    private fun optInt(r: JsonReader, def: Int): Int = when (r.peek()) {
        JsonToken.NULL -> { r.nextNull(); def }
        JsonToken.NUMBER -> runCatching { r.nextInt() }.getOrElse { def }
        JsonToken.STRING -> r.nextString().trim().toIntOrNull() ?: def
        else -> { runCatching { r.skipValue() }; def }
    }

    // ------------------------------------------------------------------ 远程更新

    /** 手动更新的结果（设置页据此弹 toast / 刷新概况） */
    data class UpdateResult(
        val ok: Boolean,
        val message: String,
        val version: Int = 0,
        val count: Int = 0
    )

    /** 是否正在更新题库（避免家长连点重复下载） */
    @Volatile
    private var updating = false

    fun isUpdating(): Boolean = updating

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * 家长手动「更新题库」：无视 12 小时节流与版本比较，强制拉一次远程题库。
     *
     * 全程在后台线程：清单 6KB + 题库 7.5MB，电视上网络慢，绝不能卡主线程。
     * 结果回调切回主线程。
     */
    fun updateFromRemote(ctx: Context, callback: (UpdateResult) -> Unit) {
        val app = ctx.applicationContext
        if (updating) {
            mainHandler.post { callback(UpdateResult(false, "正在更新中，请稍候…")) }
            return
        }
        updating = true
        Thread({
            val result = try {
                doRemoteUpdate(app, forced = true)
            } catch (t: Throwable) {
                Log.w(TAG, "手动更新题库失败", t)
                // 家长最容易踩的是把题库放 http 地址：系统直接拦掉明文请求，
                // 原始异常是 "Cleartext HTTP traffic ... not permitted"，看不懂，换成直白提示。
                val raw = t.message.orEmpty()
                val reason = when {
                    raw.contains("Cleartext", ignoreCase = true) -> "题库地址需使用 https 地址"
                    raw.isBlank() -> "未知错误"
                    else -> raw
                }
                UpdateResult(false, "更新失败：$reason")
            }
            updating = false
            Settings.lastUpdateCheck = System.currentTimeMillis()
            if (result.ok) Settings.lastBankUpdateText = result.message
            mainHandler.post { callback(result) }
        }, "bank-manual-update").apply { isDaemon = true }.start()
    }

    private fun checkRemoteUpdate(ctx: Context) {
        val url = Settings.remoteUrl
        if (url.isBlank()) return

        // 12 小时内不重复检查
        val now = System.currentTimeMillis()
        if (now - Settings.lastUpdateCheck < 12 * 3600 * 1000L) return
        Settings.lastUpdateCheck = now

        val r = doRemoteUpdate(ctx, forced = false)
        Log.i(TAG, "自动检查题库：${r.message}")
    }

    /**
     * 真正执行一次远程题库更新。
     *
     * @param forced true=家长手动触发（版本相同也重下）；false=启动时自动检查（仅版本更高才下）
     */
    private fun doRemoteUpdate(ctx: Context, forced: Boolean): UpdateResult {
        val url = Settings.remoteUrl
        if (url.isBlank()) return UpdateResult(false, "未配置题库仓库地址")

        val manifestText = httpGet(url)
            ?: return UpdateResult(false, "无法连接题库仓库（网络或地址不可用）")
        val manifest = try {
            JSONObject(manifestText)
        } catch (t: Throwable) {
            return UpdateResult(false, "题库清单格式错误")
        }

        val remoteVersion = manifest.optInt("version", 0)
        val localVersion = Settings.localBankVersion
        if (!forced && remoteVersion <= localVersion) {
            return UpdateResult(true, "题库已是最新 v$localVersion", localVersion, size())
        }

        val questionsUrl = resolveUrl(url, manifest.optString("questionsUrl"))
        val expectMd5 = manifest.optString("md5").lowercase()
        if (questionsUrl.isBlank()) return UpdateResult(false, "题库清单缺少 questionsUrl")

        // 直接落盘并同时算 md5：7.5MB 题库若整包读进内存再转字节数组，
        // 电视（Android 6，内存紧张）上很容易在下载瞬间被系统杀掉，边下边写最稳。
        val target = File(ctx.filesDir, REMOTE_FILE)
        val tmp = File(ctx.filesDir, "$REMOTE_FILE.tmp")
        val gotMd5 = httpDownloadToFile(questionsUrl, tmp)
            ?: return UpdateResult(false, "题库文件下载失败，已保留原题库")
        if (expectMd5.isNotBlank() && gotMd5 != expectMd5) {
            Log.w(TAG, "题库 md5 校验失败（本地=$gotMd5 远端=$expectMd5），丢弃")
            tmp.delete()
            return UpdateResult(false, "题库校验失败（文件不完整），已保留原题库")
        }

        // 先解析到临时列表做体检：任何一个年级题量不足都拒收，绝不拿残缺题库顶掉能用的
        val parsed = ArrayList<Question>(20000)
        // 流式解析：不再把 7.5MB 整包 readText 成 String（48MB 堆上限的电视上必 OOM）
        val ver = try {
            FileInputStream(tmp).use { ins -> parseStream(ins, parsed) }
        } catch (t: Throwable) {
            Log.w(TAG, "题库文件解析异常（${tmp.length()} 字节）", t)
            null
        } ?: run {
            tmp.delete()
            return UpdateResult(false, "题库文件解析失败，已保留原题库")
        }
        val thin = Settings.ALL_GRADES.filter { g -> parsed.count { it.grade == g } < MIN_GRADE_COUNT }
        if (thin.isNotEmpty()) {
            tmp.delete()
            return UpdateResult(
                false,
                "题库不完整（" + thin.joinToString("、") { "${it}年级" } + "题量不足），已保留原题库"
            )
        }

        // 完整题库已经在 tmp 里：原子改名顶掉旧题库，中途失败绝不破坏现有可用题库
        if (!(tmp.renameTo(target) || run { tmp.copyTo(target, overwrite = true); tmp.delete() })) {
            return UpdateResult(false, "题库写入失败（存储不可写），已保留原题库")
        }

        Settings.remoteVersion = remoteVersion
        Settings.localBankVersion = ver
        Settings.bankSource = "remote"
        commit(parsed)
        RunLog.add("Bank", "题库已更新到 v$ver，共 ${parsed.size} 题")
        Log.i(TAG, "题库已更新到 v$ver，共 ${parsed.size} 题")
        return UpdateResult(true, "题库已更新：v$ver，共 ${parsed.size} 题", ver, parsed.size)
    }

    /** 把清单里的相对路径补成绝对地址（questionsUrl 写文件名即可） */
    private fun resolveUrl(base: String, path: String): String {
        val p = path.trim()
        if (p.isEmpty()) return ""
        if (p.startsWith("http://") || p.startsWith("https://")) return p
        val idx = base.lastIndexOf('/')
        if (idx <= "https://".length) return p
        return base.substring(0, idx + 1) + p
    }

    private fun httpGet(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                // 题库文件 7.5MB，电视 WiFi 慢时 10 秒不够用
                readTimeout = 30000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json,text/plain,*/*")
                setRequestProperty("User-Agent", "tvquiz-bank/1.0")
            }
            if (conn.responseCode != 200) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (t: Throwable) {
            Log.d(TAG, "下载失败 $url: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 下载到文件，边写边算 MD5（避免整包读进内存）。
     *
     * @return 内容的 MD5（小写十六进制）；失败返回 null，调用方负责删临时文件
     */
    private fun httpDownloadToFile(url: String, target: File): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 60000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json,text/plain,*/*")
                setRequestProperty("User-Agent", "tvquiz-bank/1.0")
            }
            if (conn.responseCode != 200) {
                Log.w(TAG, "题库下载 HTTP ${conn.responseCode}")
                return null
            }
            val md = MessageDigest.getInstance("MD5")
            conn.inputStream.use { input ->
                FileOutputStream(target).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                    out.flush()
                    out.fd.sync()
                }
            }
            val sb = StringBuilder()
            for (b in md.digest()) sb.append(String.format("%02x", b))
            sb.toString()
        } catch (t: Throwable) {
            Log.d(TAG, "题库下载失败 $url: ${t.message}")
            target.delete()
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun md5(s: String): String {
        val md = MessageDigest.getInstance("MD5")
        val bytes = md.digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in bytes) sb.append(String.format("%02x", b))
        return sb.toString()
    }
}
