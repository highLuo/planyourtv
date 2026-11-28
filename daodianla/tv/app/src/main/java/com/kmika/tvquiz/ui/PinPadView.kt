package com.kmika.tvquiz.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.kmika.tvquiz.R
import com.kmika.tvquiz.core.PinStore
import com.kmika.tvquiz.core.compatColor
import com.kmika.tvquiz.core.Settings
import kotlin.math.min

/**
 * 家长 PIN 面板。纯遥控器可操作：方向键移动、OK 键输入。
 * 输满 4 位自动校验，错误则清空并提示。
 */
@SuppressLint("ViewConstructor")
class PinPadView(context: Context) : FrameLayout(context) {

    var onVerified: (() -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    private lateinit var dotsView: TextView
    private lateinit var hintView: TextView
    private lateinit var titleView: TextView

    /** 设置面板标题；传 null 恢复默认「家长验证」 */
    fun setPrompt(prompt: String?) {
        if (::titleView.isInitialized) titleView.text = prompt ?: DEFAULT_TITLE
    }
    private val buffer = StringBuilder()
    private val keys = ArrayList<TextView>()

    /** 连续输错次数与锁定截止时刻：防止 4 位 PIN 被遥控器暴力试出来 */
    private var failCount = 0
    private var lockedUntil = 0L

    /** 正在后台校验（PBKDF2 有几百毫秒延迟，避免连点确定重复提交） */
    private var verifying = false

    /** 右侧二维码卡片与图片，尺寸在键盘完成布局后按键盘高度回填 */
    private var qrCard: FrameLayout? = null
    private var qrImage: ImageView? = null
    /** 左侧内容列（键盘在列内的底部一行），宽度随二维码卡片宽度一起回填 */
    private var contentLp: LinearLayout.LayoutParams? = null

    init {
        setBackgroundResource(R.drawable.bg_root)
        isFocusable = true
        isFocusableInTouchMode = true
        build()
    }

    private fun build() {
        // 横向两栏：左侧 PIN 键盘，右侧作者微信二维码卡片（中文说明由 App 渲染，缩略后也能读清）
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            // 整组（键盘 + 二维码）水平居中，左右留白对称，不靠 weight 硬撑
            gravity = Gravity.CENTER
            // 上下留白收窄：1080p 电视约 540dp 可用高度，原来 96dp 内边距直接把键盘顶出屏幕
            setPadding(dp(48), dp(20), dp(48), dp(20))
        }
        addView(
            row,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val rootLp = LinearLayout.LayoutParams(dp(348), ViewGroup.LayoutParams.MATCH_PARENT)
        contentLp = rootLp
        row.addView(root, rootLp)

        titleView = TextView(context).apply {
            text = DEFAULT_TITLE
            setTextColor(context.compatColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        root.addView(titleView, wrap())

        hintView = TextView(context).apply {
            text = "请输入 4 位家长 PIN"
            setTextColor(context.compatColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(10))
        }
        root.addView(hintView, wrap())

        dotsView = TextView(context).apply {
            setTextColor(context.compatColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            letterSpacing = 0.4f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(dotsView, wrap())

        // 3 列键盘：1-9、删除、0、确定
        val layout = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("删除", "0", "确定")
        )
        // 底部一行：键盘 + 二维码卡片。两者同属这一行、都是 MATCH_PARENT 高度，
        // 卡片高度天然等于按键块高度，上下自动齐平，不依赖任何写死的尺寸。
        val bottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        // 键盘区整体用 weight 吃掉剩余高度，4 行再等分，任何分辨率都不会顶出屏幕
        val keyboard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        // 键盘列宽 = 3 个按键 104dp + 每键左右各 6dp 外边距 = 348dp
        bottomRow.addView(
            keyboard,
            LinearLayout.LayoutParams(
                dp(348), ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        for (row in layout) {
            val rowView = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            keyboard.addView(
                rowView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )
            for (label in row) {
                val key = makeKey(label)
                val lp = LinearLayout.LayoutParams(dp(104), ViewGroup.LayoutParams.MATCH_PARENT)
                lp.marginStart = dp(6)
                lp.marginEnd = dp(6)
                lp.topMargin = dp(5)
                lp.bottomMargin = dp(5)
                rowView.addView(key, lp)
                keys.add(key)
            }
        }

        if (qrEnabled()) {
            bottomRow.addView(
                qrBlock(),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply { marginStart = dp(40) }
            )
        }
        root.addView(
            bottomRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        val tip = TextView(context).apply {
            text = "长按返回键可收起本面板"
            setTextColor(context.compatColor(R.color.text_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(tip, wrap())

        // 键盘高度由 weight 撑出，布局完成后再把二维码卡高度对齐到键盘块，做到上下齐平
        keyboard.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
            val kh = bottom - top
            if (kh > 0) v.post { applyQrSize(kh) }
        }
    }

    /**
     * 右侧二维码卡片：白底圆角卡，高度与左侧按键块完全一致（同属一行，均为 MATCH_PARENT）。
     * 卡内留一圈内边距，宽度按原图比例反算，避免二维码被拉伸或被卡片拉大。
     */
    private fun qrBlock(): LinearLayout {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }

        val image = ImageView(context).apply {
            setImageResource(R.drawable.qr_contact)
            // 高度跟随卡片，宽度由 applyQrSize 按原图比例反算，FIT_XY 不会产生拉伸变形
            scaleType = ImageView.ScaleType.FIT_XY
            contentDescription = "扫码添加微信：谷子熟了 AI 私有化"
        }
        val pad = dp(10)
        val card = FrameLayout(context).apply {
            setBackgroundResource(R.drawable.bg_qr_card)
            clipToOutline = true
            setPadding(pad, pad, pad, pad)
        }
        card.addView(
            image,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        qrImage = image
        qrCard = card
        col.addView(
            card,
            LinearLayout.LayoutParams(dp(180), ViewGroup.LayoutParams.MATCH_PARENT)
        )
        return col
    }

    /** 屏幕太窄（手机/投屏小窗）时不出二维码，避免挤掉键盘 */
    private fun qrEnabled(): Boolean =
        resources.displayMetrics.widthPixels >= dp(720)

    /**
     * 按键盘块高度反算卡片宽度：卡高恒等于键盘块高（布局层面已保证），
     * 宽度 = (高度 - 内边距×2) × 原图宽高比 + 内边距×2，再兜一个屏宽上限。
     */
    private fun applyQrSize(keyboardHeight: Int) {
        val card = qrCard ?: return
        val pad = dp(10)
        val dm = resources.displayMetrics
        val maxInnerW = (dm.widthPixels * 0.30f).toInt()
        val innerH = (keyboardHeight - pad * 2).coerceAtLeast(dp(60))
        var innerW = (innerH * IMG_RATIO).toInt()
        if (innerW > maxInnerW) innerW = maxInnerW
        val w = innerW + pad * 2
        val lp = card.layoutParams as LinearLayout.LayoutParams
        if (lp.width != w) {
            lp.width = w
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            card.layoutParams = lp
        }
        // 左列宽度 = 键盘列 348dp + 间距 40dp + 卡片宽，保证整组水平居中且不被裁切
        contentLp?.let { clp ->
            val target = dp(348) + dp(40) + w
            if (clp.width != target) {
                clp.width = target
                card.requestLayout()
            }
        }
    }

    private fun makeKey(label: String): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(context.compatColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (label.length > 1) 20f else 26f)
            setBackgroundResource(R.drawable.bg_option)
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setOnClickListener { handleKey(label) }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER ||
                        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
                ) {
                    handleKey(label)
                    true
                } else {
                    false
                }
            }
        }
    }

    private fun handleKey(label: String) {
        // 连续输错被锁定期间，任何按键都不再接受，防止孩子拿遥控器把 4 位 PIN 试穿
        if (isLocked()) return
        when (label) {
            "删除" -> {
                if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.length - 1)
                refreshDots()
            }
            "确定" -> verify()
            else -> {
                if (buffer.length < 4) {
                    buffer.append(label)
                    refreshDots()
                    if (buffer.length == 4) postDelayed({ verify() }, 120)
                }
            }
        }
    }

    /**
     * 校验 PIN（改造项 ⑧）。
     *
     * 旧实现是 `buffer.toString() == Settings.pin` 明文比对，PIN 本身也明文落盘。
     * 现在交给 [PinStore]：PBKDF2 派生 + 常量时间比对，老明文格式首次命中后自动迁移。
     *
     * PBKDF2 60000 次迭代在电视盒子上约 200~400ms，**必须**放后台线程，
     * 否则遥控器连按会在主线程卡出明显掉帧。
     */
    private fun verify() {
        if (isLocked() || verifying) return
        if (buffer.length < 4) {
            hintView.text = "请输入 4 位 PIN"
            return
        }
        val input = buffer.toString()
        val ctx = context.applicationContext
        verifying = true
        // 校验期间给个「等待」提示，家长不会以为是遥控器没反应又按一遍
        hintView.text = "校验中…"
        hintView.setTextColor(context.compatColor(R.color.text_secondary))
        Thread({
            val ok = PinStore.verify(ctx, input)
            post {
                verifying = false
                if (ok) {
                    PinStore.recordSuccess(ctx)
                    // 改造项 ⑧：验证通过开一个 120 秒的家长会话窗口，
                    // 这一窗口内进系统设置不再弹题、连续操作不必反复输 PIN
                    PinStore.markParentSession(ctx)
                    failCount = 0
                    onVerified?.invoke()
                } else {
                    onWrong(ctx)
                }
            }
        }, "pin-verify").apply { isDaemon = true }.start()
    }

    /** 输错处理：失败计数与锁定时长全部由 [PinStore] 持久化（杀进程也绕不过） */
    private fun onWrong(ctx: android.content.Context) {
        buffer.setLength(0)
        refreshDots()
        failCount++
        val lockMs = PinStore.recordFail(ctx)
        if (lockMs > 0L) {
            lockedUntil = SystemClock.elapsedRealtime() + lockMs
            failCount = 0
            hintView.text = "错误次数过多，请 ${lockMs / 1000} 秒后重试"
            hintView.setTextColor(context.compatColor(R.color.danger))
            removeCallbacks(unlockTask)
            postDelayed(unlockTask, lockMs)
            return
        }
        val remain = MAX_FAILS - failCount
        hintView.text = "PIN 不正确，请重试（还可试 $remain 次）"
        hintView.setTextColor(context.compatColor(R.color.danger))
        removeCallbacks(restoreHintTask)
        postDelayed(restoreHintTask, 2000)
    }

    /** 锁定判定同时看内存与持久化：进程被杀重开后锁定依然有效 */
    private fun isLocked(): Boolean {
        if (lockedUntil > 0L && SystemClock.elapsedRealtime() < lockedUntil) return true
        return PinStore.lockedRemainingMs(context.applicationContext) > 0L
    }

    /** 锁定结束：恢复提示与输入 */
    private val unlockTask = Runnable {
        lockedUntil = 0L
        buffer.setLength(0)
        refreshDots()
        restoreHint()
        keys.getOrNull(0)?.requestFocus()
    }

    private val restoreHintTask = Runnable { restoreHint() }

    private fun restoreHint() {
        hintView.text = "请输入 4 位家长 PIN"
        hintView.setTextColor(context.compatColor(R.color.text_secondary))
    }

    private fun refreshDots() {
        val sb = StringBuilder()
        for (i in 0 until 4) {
            sb.append(if (i < buffer.length) "●" else "○")
            if (i < 3) sb.append("  ")
        }
        dotsView.text = sb.toString()
    }

    fun reset() {
        buffer.setLength(0)
        refreshDots()
        // 锁定状态要保留：否则孩子关掉面板再长按一次就能重置次数，限流形同虚设
        if (isLocked()) {
            val left = ((lockedUntil - SystemClock.elapsedRealtime()) / 1000).toInt().coerceAtLeast(1)
            hintView.text = "错误次数过多，请 $left 秒后重试"
            hintView.setTextColor(context.compatColor(R.color.danger))
            return
        }
        restoreHint()
    }

    fun requestPinFocus() {
        keys.getOrNull(0)?.post { keys.getOrNull(0)?.requestFocus() }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val digit = digitOf(event.keyCode)
            if (digit != null) {
                handleKey(digit)
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DEL) {
                handleKey("删除")
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun digitOf(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> "0"
        KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> "1"
        KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> "2"
        KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> "3"
        KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> "4"
        KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> "5"
        KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> "6"
        KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> "7"
        KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> "8"
        KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> "9"
        else -> null
    }

    private companion object {
        /** 二维码原图宽高比（888 x 1131） */
        const val IMG_RATIO = 888f / 1131f

        /** 面板默认标题 */
        const val DEFAULT_TITLE = "家长验证"

        /** 连续输错多少次后锁定 */
        const val MAX_FAILS = 5

        /** 锁定时长：30 秒 */
        const val LOCK_MS = 30_000L
    }

    override fun onDetachedFromWindow() {
        // 面板被移除时必须撤掉延时任务，否则解锁回调会攥着已废弃的 View 跑
        removeCallbacks(unlockTask)
        removeCallbacks(restoreHintTask)
        super.onDetachedFromWindow()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun wrap(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
}
