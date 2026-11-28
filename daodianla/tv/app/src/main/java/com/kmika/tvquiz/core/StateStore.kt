package com.kmika.tvquiz.core

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * A/B 双槽轮换的原子状态存储。
 *
 * 为什么不用 SharedPreferences：
 * 本工程的核心诉求是「弹窗显示前状态必须已经 fsync 到磁盘」，
 * 直接断电时不能有任何丢失窗口。这里用「写临时文件 -> sync -> rename」
 * 的经典原子落盘方式，并维护两个槽位轮换写，读取时取 seq 更大且能解析的那份，
 * 即使其中一份被写坏也能回退到另一份。
 */
object StateStore {

    private const val TAG = "StateStore"
    private const val SLOT_A = "state_a.json"
    private const val SLOT_B = "state_b.json"
    private const val TMP = "state.tmp"

    private lateinit var dir: File
    private var cache: RuntimeState? = null
    private var lastSlot: String = SLOT_A

    fun init(ctx: Context) {
        dir = File(ctx.filesDir, "state").apply { mkdirs() }
    }

    @Synchronized
    fun load(): RuntimeState {
        cache?.let { return it }

        val a = readSlot(File(dir, SLOT_A))
        val b = readSlot(File(dir, SLOT_B))

        val best: RuntimeState
        when {
            a == null && b == null -> best = RuntimeState()
            a == null -> {
                best = b!!
                lastSlot = SLOT_B
            }
            b == null -> {
                best = a
                lastSlot = SLOT_A
            }
            a.seq >= b.seq -> {
                best = a
                lastSlot = SLOT_A
            }
            else -> {
                best = b
                lastSlot = SLOT_B
            }
        }
        cache = best
        return best
    }

    /**
     * 落盘。返回 true 表示已经 fsync 成功。
     * 调用方必须等到 true 之后才允许把弹窗显示出来。
     */
    @Synchronized
    fun save(state: RuntimeState): Boolean {
        state.seq += 1
        val targetName = if (lastSlot == SLOT_A) SLOT_B else SLOT_A
        val payload = toJson(state).toByteArray(Charsets.UTF_8)
        val tmp = File(dir, TMP)

        repeat(3) { attempt ->
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(payload)
                    fos.flush()
                    fos.fd.sync()
                }
                val target = File(dir, targetName)
                if (target.exists() && !target.delete()) {
                    Log.w(TAG, "旧槽位删除失败，尝试覆盖")
                }
                val ok = tmp.renameTo(target) || run {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                if (ok) {
                    lastSlot = targetName
                    cache = state
                    return true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "落盘失败 attempt=$attempt", t)
                tmp.delete()
            }
        }
        return false
    }

    /** 仅更新内存并把当前值落盘，用于高频 tick 之外的场合 */
    @Synchronized
    fun mutate(block: (RuntimeState) -> Unit): Boolean {
        val s = load()
        block(s)
        return save(s)
    }

    @Synchronized
    fun reset() {
        cache = RuntimeState()
        save(cache!!)
    }

    private fun readSlot(f: File): RuntimeState? {
        if (!f.exists()) return null
        return try {
            fromJson(f.readText(Charsets.UTF_8))
        } catch (t: Throwable) {
            Log.w(TAG, "读取槽位失败: ${f.name}", t)
            null
        }
    }

    private fun toJson(s: RuntimeState): String {
        val o = JSONObject()
        o.put("seq", s.seq)
        o.put("pending", s.pending)
        o.put("sessionId", s.sessionId)
        o.put("pendingSince", s.pendingSince)
        o.put("triggerBootCount", s.triggerBootCount)
        o.put("currentQuestionId", s.currentQuestionId)
        o.put("optionOrder", JSONArray(s.optionOrder))
        o.put("wrongCount", s.wrongCount)
        o.put("totalElapsedMs", s.totalElapsedMs)
        o.put("askedIds", JSONArray(s.askedIds))
        o.put("powerCutDuringQuiz", s.powerCutDuringQuiz)
        o.put("watchAccumMs", s.watchAccumMs)
        o.put("lastMaxWallClock", s.lastMaxWallClock)
        o.put("lastSubject", s.lastSubject)
        o.put("lastBootCount", s.lastBootCount)
        return o.toString()
    }

    private fun fromJson(str: String): RuntimeState? {
        return try {
            val o = JSONObject(str)
            val order = o.optJSONArray("optionOrder")?.let { arr ->
                (0 until arr.length()).map { arr.getInt(it) }
            } ?: listOf(0, 1, 2, 3)

            val asked = o.optJSONArray("askedIds")?.let { arr ->
                (0 until arr.length()).map { arr.getString(it) }.toMutableList()
            } ?: mutableListOf()

            RuntimeState(
                seq = o.optLong("seq", 0L),
                pending = o.optBoolean("pending", false),
                sessionId = o.optString("sessionId", ""),
                pendingSince = o.optLong("pendingSince", 0L),
                triggerBootCount = o.optInt("triggerBootCount", -1),
                currentQuestionId = o.optString("currentQuestionId", ""),
                optionOrder = order,
                wrongCount = o.optInt("wrongCount", 0),
                totalElapsedMs = o.optLong("totalElapsedMs", 0L),
                askedIds = asked,
                powerCutDuringQuiz = o.optInt("powerCutDuringQuiz", 0),
                watchAccumMs = o.optLong("watchAccumMs", 0L),
                lastMaxWallClock = o.optLong("lastMaxWallClock", 0L),
                lastSubject = o.optString("lastSubject", ""),
                lastBootCount = o.optInt("lastBootCount", -1)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "状态解析失败", t)
            null
        }
    }
}
