package com.kmika.tvquiz.core

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 家长 PIN 的存储与校验（1.0.22 / 改造项 ⑧）。
 *
 * ## 为什么不再明文存
 *
 * 旧实现把 4 位 PIN 明文写在 SharedPreferences 里，只要电视被 root、
 * 或被 adb backup / run-as 读到 preferences 文件，PIN 就直接泄露 ——
 * 而 PIN 是家长解锁、改设置、退出学霸模式的唯一凭据，泄露等于防护失效。
 *
 * 新格式：PBKDF2WithHmacSHA1（60000 次迭代 / 256 bit 派生 / 16 字节随机盐），
 * 只存 Base64 后的盐和摘要，比对用 [MessageDigest.isEqual]（常量时间，避免计时侧信道）。
 *
 * ## 老数据迁移
 *
 * 存量机器的 `pin` 明文键仍然存在。校验时若发现没有 `pin_hash`，
 * 就按明文比对一次，命中后**立刻**升级成哈希并删掉明文键，
 * 家长无感、且升级后旧键不会残留。
 *
 * ## 暴力破解防护
 *
 * 4 位 PIN 只有 1 万种组合，遥控器逐位试很快。这里做「累计失败递增锁定」：
 * 连错 3 次起开始锁，越错锁越久（30s → 60s → 120s → 300s 封顶），
 * 成功一次即清零。计数与锁定时间落在 prefs 里，杀掉进程也绕不过去。
 *
 * ## 家长会话（复用一个短窗口）
 *
 * 验证成功后的 120 秒内视为「家长在场」：这一窗口内进系统设置不再弹题、
 * 答题页退出学霸模式不再重复要 PIN。任何一次校验都会续期该窗口。
 */
object PinStore {

    private const val TAG = "PinStore"

    /** 与 [Settings] 共用同一个 preferences 文件，避免出现两份配置 */
    private const val PREF = "tvquiz_settings"

    /** 旧版明文 PIN 的键名（迁移后会被删除） */
    private const val KEY_LEGACY = "pin"

    private const val KEY_HASH = "pin_hash"
    private const val KEY_SALT = "pin_salt"

    /** 累计失败次数（成功后清零） */
    private const val KEY_FAILS = "pin_fail_count"

    /** 锁定截止时刻（elapsedRealtime 基准，重启即失效，符合「重启后重新可试」的预期） */
    private const val KEY_LOCK_UNTIL = "pin_lock_until"

    /**
     * 家长会话截止时刻（elapsedRealtime 基准）。
     *
     * 单独用它在重启后不可靠：elapsedRealtime 是「开机至今」，重启会归零，
     * 重启前存下的窗口截止值会变成一个很大的数，于是会话被判成「还在有效期内」。
     * 所以必须配合 [KEY_SESSION_UNTIL_WALL] 双时钟校验。
     */
    private const val KEY_SESSION_UNTIL = "parent_session_until"

    /** 家长会话截止时刻（currentTimeMillis 基准，重启后仍然可比对） */
    private const val KEY_SESSION_UNTIL_WALL = "parent_session_until_wall"

    /** PBKDF2 迭代次数：60000 在 Amlogic S905 上约 200~400ms，放后台线程可接受 */
    const val ITERATIONS = 60_000

    private const val KEY_LEN_BITS = 256
    private const val SALT_BYTES = 16

    /** 家长会话窗口：120 秒 */
    const val SESSION_MS = 120_000L

    private var prefs: SharedPreferences? = null

    fun init(ctx: Context) {
        if (prefs == null) {
            prefs = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        }
    }

    private fun sp(ctx: Context? = null): SharedPreferences? {
        if (prefs == null && ctx != null) init(ctx)
        return prefs
    }

    // ------------------------------------------------------------------ 校验

    /**
     * 校验输入（**阻塞**，PBKDF2 需要几百毫秒，必须在后台线程调用）。
     *
     * @return true 表示 PIN 正确；老明文格式命中时会顺带完成迁移。
     */
    fun verify(ctx: Context, input: String): Boolean {
        val p = sp(ctx) ?: return false
        val storedHash = p.getString(KEY_HASH, null)
        if (storedHash.isNullOrBlank()) return verifyLegacy(p, input)
        val saltText = p.getString(KEY_SALT, null)
        if (saltText.isNullOrBlank()) {
            // 哈希在、盐丢了：数据不完整，只能拒绝，提示家长重设
            Log.w(TAG, "PIN 盐缺失，无法校验")
            return false
        }
        return try {
            val salt = Base64.decode(saltText, Base64.NO_WRAP)
            val expect = Base64.decode(storedHash, Base64.NO_WRAP)
            val actual = derive(input, salt)
            MessageDigest.isEqual(expect, actual)
        } catch (t: Throwable) {
            Log.w(TAG, "PIN 校验异常: ${t.message}")
            false
        }
    }

    /** 老明文格式：比对成功后立刻升级为哈希，并删掉明文键 */
    private fun verifyLegacy(p: SharedPreferences, input: String): Boolean {
        val legacy = p.getString(KEY_LEGACY, "0000") ?: "0000"
        if (input != legacy) return false
        try {
            writeHash(p, legacy)
            p.edit().remove(KEY_LEGACY).apply()
            RunLog.add("PIN", "老明文 PIN 已升级为 PBKDF2 存储")
        } catch (t: Throwable) {
            Log.w(TAG, "PIN 迁移失败: ${t.message}")
        }
        return true
    }

    /** 设置新 PIN（同步写盘，调用方负责放到后台线程） */
    fun setPin(ctx: Context, pin: String) {
        val p = sp(ctx) ?: return
        writeHash(p, pin)
        p.edit().remove(KEY_LEGACY).apply()
        recordSuccess(ctx)
        // 改密等于换了门锁：改密时那次校验换来的会话窗口必须立刻作废，
        // 否则家长改完退出再进设置会一路免验，「改密后不用输 PIN」就是这么来的
        clearParentSession(ctx)
        RunLog.add("PIN", "PIN 已更新，家长会话已作废")
    }

    private fun writeHash(p: SharedPreferences, pin: String) {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val hash = derive(pin, salt)
        p.edit()
            .putString(KEY_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
            .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .apply()
    }

    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_LEN_BITS)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
                .generateSecret(spec)
                .encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** 设置页展示用：永远只显示掩码，不再回显真实 PIN */
    fun displayText(): String = "****（已加密存储）"

    // ------------------------------------------------------------------ 失败锁定

    /**
     * 记录一次失败，返回本次锁定时长（0 表示不锁）。
     *
     * 锁定曲线：1~2 次不锁；第 3 次 30s；第 4 次 60s；第 5 次 120s；再往后 300s 封顶。
     */
    fun recordFail(ctx: Context): Long {
        val p = sp(ctx) ?: return 0L
        val fails = p.getInt(KEY_FAILS, 0) + 1
        val lockMs = when {
            fails < 3 -> 0L
            fails == 3 -> 30_000L
            fails == 4 -> 60_000L
            fails == 5 -> 120_000L
            else -> 300_000L
        }
        val edit = p.edit().putInt(KEY_FAILS, fails)
        if (lockMs > 0L) {
            edit.putLong(KEY_LOCK_UNTIL, SystemClock.elapsedRealtime() + lockMs)
        }
        edit.apply()
        if (lockMs > 0L) {
            RunLog.add("PIN", "连续失败 $fails 次，锁定 ${lockMs / 1000} 秒")
        }
        return lockMs
    }

    fun recordSuccess(ctx: Context) {
        val p = sp(ctx) ?: return
        p.edit()
            .putInt(KEY_FAILS, 0)
            .putLong(KEY_LOCK_UNTIL, 0L)
            .apply()
    }

    /** 距解锁还剩多少毫秒；0 表示未锁定 */
    fun lockedRemainingMs(ctx: Context? = null): Long {
        val p = sp(ctx) ?: return 0L
        val until = p.getLong(KEY_LOCK_UNTIL, 0L)
        if (until <= 0L) return 0L
        val left = until - SystemClock.elapsedRealtime()
        return if (left > 0L) left else 0L
    }

    fun failCount(ctx: Context? = null): Int = sp(ctx)?.getInt(KEY_FAILS, 0) ?: 0

    // ------------------------------------------------------------------ 家长会话

    /**
     * 校验通过后调用：开一个 120 秒的家长会话窗口。
     *
     * 两个时钟同时记：elapsedRealtime 防「用户改系统时间」，currentTimeMillis 防
     * 「重启后 elapsed 归零导致旧窗口看起来还没过期」。
     */
    fun markParentSession(ctx: Context) {
        val p = sp(ctx) ?: return
        p.edit()
            .putLong(KEY_SESSION_UNTIL, SystemClock.elapsedRealtime() + SESSION_MS)
            .putLong(KEY_SESSION_UNTIL_WALL, System.currentTimeMillis() + SESSION_MS)
            .apply()
    }

    /**
     * 家长会话是否有效。
     *
     * 双时钟校验：两个截止时刻都必须在未来才算有效；任一过期就立即清除并返回无效。
     * 只有旧的 elapsed 键、没有 wall 键的历史数据（升级前留下的）一律判无效——
     * 无法判断它是否跨过重启，宁可让家长多输一次 PIN。
     *
     * [touch] 为 true 时命中会续期（滑动窗口）——用于「家长正在连续操作」的场景，
     * 例如刚验完 PIN 进系统设置、返回后又进了一次。
     */
    fun isParentSessionValid(ctx: Context, touch: Boolean = true): Boolean {
        val p = sp(ctx) ?: return false
        val untilElapsed = p.getLong(KEY_SESSION_UNTIL, 0L)
        val untilWall = p.getLong(KEY_SESSION_UNTIL_WALL, 0L)
        // 缺任一截止值（含升级前只有 elapsed 的旧数据）→ 无效
        if (untilElapsed <= 0L || untilWall <= 0L) {
            clearParentSession(ctx)
            return false
        }
        if (SystemClock.elapsedRealtime() >= untilElapsed) {
            clearParentSession(ctx)
            return false
        }
        if (System.currentTimeMillis() >= untilWall) {
            clearParentSession(ctx)
            return false
        }
        if (touch) markParentSession(ctx)
        return true
    }

    fun clearParentSession(ctx: Context) {
        sp(ctx)?.edit()
            ?.putLong(KEY_SESSION_UNTIL, 0L)
            ?.putLong(KEY_SESSION_UNTIL_WALL, 0L)
            ?.apply()
    }
}
