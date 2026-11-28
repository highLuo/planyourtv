package com.kmika.tvquiz.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.kmika.tvquiz.R
import com.kmika.tvquiz.core.RunLog
import com.kmika.tvquiz.core.compatColor
import com.kmika.tvquiz.data.Question
import com.kmika.tvquiz.data.QuizEngine

/**
 * 答题界面。悬浮窗和兜底 Activity 共用这一套 View，保证两端观感一致。
 *
 * 交互约定：
 * - 方向键在选项间移动，OK 键（DPAD_CENTER / ENTER）选中；
 * - BACK / ESC 一律吞掉，不允许退出；
 * - 长按 MENU 或 BACK 3 秒 -> 家长 PIN 面板（防死循环唯一出口）。
 */
@SuppressLint("ViewConstructor")
class QuizUi(context: Context) : FrameLayout(context) {

    companion object {
        private const val LONG_PRESS_MS = 3000L
        private const val OPTION_COUNT = 4

        /** 隐藏入口②：焦点已在最上方时，上键短按累计 5 次唤出家长验证 */
        private const val UP_TAP_TRIGGER_COUNT = 5

        /** 5 次短按必须落在这个滑动窗口内，避免孩子正常操作被误判成连按 */
        private const val UP_TAP_WINDOW_MS = 900L

        /**
         * 算作「家长入口」的按键。
         *
         * 不同电视/机顶盒遥控器上那颗「菜单」键发出的键值并不统一，常见三种：
         * - 标准 KEYCODE_MENU(82)：AOSP / 大部分盒子；
         * - KEYCODE_SETTINGS(176)：不少国产电视把这个键映射成「设置」；
         * - KEYCODE_INFO(165) / KEYCODE_HELP(259)：少数老机型。
         * 因此这里做并集，任一键长按 3 秒都进家长验证；BACK / ESCAPE 照旧。
         */
        private val PIN_ENTRY_KEYS = intArrayOf(
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_HELP,
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_ESCAPE
        )

        private fun isPinEntryKey(keyCode: Int): Boolean = PIN_ENTRY_KEYS.contains(keyCode)

        /** 反馈条默认停留时长；答对时按 [CORRECT_HOLD_MS] 加长 */
        const val DEFAULT_FEEDBACK_MS = 2600L

        /**
         * 每题限时按本题年级分三档，血条从 0 走到满即超时：
         * 1~2 年级 60 秒（低年级读题慢）、3 年级 45 秒、4~6 年级 30 秒。
         *
         * 走满仍未作答即视为超时，由宿主换下一题（不记答错、不计错误次数）。
         * 具体取哪一档由 [timeLimitMsForGrade] 决定，实际使用的时限存在
         * [quizTimeLimitMs]，每次 [render] 换题时按新题年级刷新。
         */
        const val TIME_LIMIT_GRADE_LOW_MS = 60_000L
        const val TIME_LIMIT_GRADE_MID_MS = 45_000L
        const val TIME_LIMIT_GRADE_HIGH_MS = 30_000L

        /**
         * 年级到时限的映射。
         *
         * 只认 1~6 年级；越界值（题库缺 grade、脏数据）由调用方先回退到
         * 设置区间的下界，这里再兜一层中档，避免分母为 0 或负数把血条算炸。
         */
        fun timeLimitMsForGrade(grade: Int): Long = when (grade) {
            in 1..2 -> TIME_LIMIT_GRADE_LOW_MS
            3 -> TIME_LIMIT_GRADE_MID_MS
            in 4..6 -> TIME_LIMIT_GRADE_HIGH_MS
            else -> TIME_LIMIT_GRADE_MID_MS
        }

        /** 血条刷新间隔：40ms ≈ 25fps，电视上够顺滑，又不至于每帧都重绘整块题干 */
        private const val BAR_TICK_MS = 40L

        /**
         * 边框走满后的定格时长。
         *
         * 本题时限走完后先让进度停在 1f 保持一下再换题，否则最后一帧的闭合边框
         * 会和换题同帧发生，肉眼看到的就是「还差一小截就没了」。
         */
        private const val BAR_FULL_HOLD_MS = 300L

        /**
         * 边框进度条尺寸。
         *
         * 线宽与改造前的卡片描边一致（2dp），圆角与 bg_tip_card_plain 的 shape 保持一致（18dp），
         * 否则进度边框会和底图圆角错开、露出毛边。
         */
        private const val BAR_STROKE_DP = 2
        private const val CARD_CORNER_DP = 18

        /** 答对后的反馈停留时长：与宿主延迟收窗时间保持一致（3 秒） */
        const val CORRECT_HOLD_MS = 3000L

        /** 题干字号区间：上限压低，避免长题干把选项区挤扁 */
        private const val STEM_MAX_SP = 30
        private const val STEM_HEIGHT_RATIO = 0.30f
        private const val STEM_MIN_SP = 12
        /** 题干软上限行数：字数多时允许放宽到 5 行，靠缩字号保持一屏 */
        private const val STEM_SOFT_MAX_LINES = 5

        /** 选项字号区间：放得下就大，放不下逐级缩到 14sp 为止 */
        private const val OPTION_MAX_SP = 26
        private const val OPTION_MIN_SP = 10
        private const val OPTION_HARD_MAX_LINES = 3
        /** 选项软上限行数：长选项允许到 4 行 */
        private const val OPTION_SOFT_MAX_LINES = 4
        /** 选项之间固定的间距（dp），与构建时的 topMargin 保持一致 */
        private const val OPTION_GAP_DP = 10
        /** 选项垂直内边距基准（dp）：空间不够时会被压缩，避免文字压扁 */
        private const val OPTION_PAD_V_DP = 8

        /**
         * 答错讲解层字号基准。整块高度超出一屏时按比例整体缩小，
         * 保证「错选 / 正确答案 / 解析」都完整显示，不截断、不挤压。
         */
        private const val REVEAL_SP_TITLE = 25f
        private const val REVEAL_SP_CHOSEN = 19f
        private const val REVEAL_SP_CORRECT = 21f
        private const val REVEAL_SP_EXPLAIN = 19f
        private const val REVEAL_SP_FOOTER = 15f
        private const val REVEAL_CHOSEN_MAX_LINES = 3
        private const val REVEAL_EXPLAIN_MAX_LINES = 7
        private const val REVEAL_MIN_RATIO = 0.55f
    }

    var onSelect: ((Int) -> Unit)? = null
    var onLongPressPin: (() -> Unit)? = null

    /**
     * 右下角设置图标被点击。宿主（悬浮窗 / 答题 Activity）负责收掉答题窗并拉起家长设置页。
     */
    var onSettingsClick: (() -> Unit)? = null

    /**
     * 任何用户操作（按键 / 触摸）回调一次，仅作计时信号，不改变任何答题状态。
     * 当前版本未接消费方（弹窗不因长时间无操作而换题或消失）。
     */
    var onUserAction: (() -> Unit)? = null

    /**
     * 血条走满（本题年级对应时限 [quizTimeLimitMs]）仍未作答时回调一次。
     *
     * 只负责「通知」，换题动作由宿主决定：宿主调 QuizEngine.replaceByTimeout()
     * 拿到新题后再 render()，UI 这边随即把血条归零重走一遍。
     */
    var onTimeout: (() -> Unit)? = null

    private lateinit var tipView: TextView
    private lateinit var tagView: TextView
    private lateinit var stemView: TextView
    private lateinit var feedbackView: TextView
    private lateinit var footerHint: TextView
    private val optionViews = ArrayList<TextView>(OPTION_COUNT)

    /**
     * 遥控器最后停在哪个选项。
     *
     * 重渲染（答错换题 / 学霸模式连答 / onResume 刷新）时必须把焦点还回这一项，
     * 否则每次刷新都跳回 A 项，孩子刚按下键选中的位置就丢了。
     */
    private var lastFocusedOption = 0

    private lateinit var contentRoot: LinearLayout
    private lateinit var optionArea: LinearLayout
    private lateinit var pinPad: PinPadView
    private lateinit var rootRow: LinearLayout
    private lateinit var hintCard: LinearLayout
    private lateinit var hintTitleView: TextView
    private lateinit var hintChips: FlowLayout
    private lateinit var hintTextView: TextView
    private lateinit var hintFooterView: TextView

    /** 温馨小提示卡片底部的累计答题统计（答对 X · 答错 Y） */
    private lateinit var statView: TextView
    private lateinit var settingsBtn: FrameLayout
    private lateinit var studyExitBtn: TextView

    // 答错讲解层
    private lateinit var revealLayer: FrameLayout
    private lateinit var revealCard: LinearLayout
    private lateinit var revealTitleView: TextView
    private lateinit var revealChosenView: TextView
    private lateinit var revealCorrectView: TextView
    private lateinit var revealExplainView: TextView
    private lateinit var revealFooterView: TextView
    private var revealOpen = false
    private var revealFocusBack = 0

    /**
     * 讲解层被 OK 关闭后，同一次按键的 UP 事件还在路上。
     *
     * 讲解层只吃 DOWN，DOWN 一进来就关层并把焦点还回选项；紧接着到达的 UP 落到
     * 刚获焦的选项上，View 会 performClick —— 孩子什么都没选，却被多判了一次作答：
     * 选中的若是错项，就又弹一次同一题的讲解（表现「一直是那道题」）；
     * 选中若是正确项，直接「答对啦」收窗。这里把这次 UP 吞掉。
     */
    private var swallowCenterUpForReveal = false

    /** 讲解期间按确认键的提示节流：避免孩子连按把提示刷成闪烁 */
    private var lastRevealHintAt = 0L

    /** 讲解刚关闭的极短窗口内忽略选项点击，兜住只发 DOWN / 直接 performClick 的 ROM */
    private var selectBlockedUntilMs = 0L

    /** 讲解层被 OK 关闭的时刻，用于给上面那次 UP 的吞键标记加超时 */
    private var revealClosedAtMs = 0L
    private var revealDone: (() -> Unit)? = null
    private val revealTask = object : Runnable {
        override fun run() {
            // 讲解倒计时到点时如果页面不在前台（切后台 / 收窗中），先不自作主张跳下一题：
            // 否则孩子切出去一会儿回来，会发现题已经换过、错题也记了账。
            // 每秒探一次，回到前台再照常推进。
            if (!isAttachedToWindow || windowVisibility != View.VISIBLE) {
                handler.postDelayed(this, 1_000L)
                return
            }
            // 换题前先把「吞掉残留确认键」的闸埋好：
            // 孩子若正好在倒计时结束这一刻按着 OK，DOWN/UP 会落到新题的选项上被判作答，
            // 等于用一次连按换来一次随机答案 —— 与「解析期间不可跳过」的初衷相冲突。
            val now = android.os.SystemClock.uptimeMillis()
            swallowCenterUpForReveal = true
            revealClosedAtMs = now
            selectBlockedUntilMs = now + 450L
            finishReveal(deliver = true)
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    /**
     * 走满定格结束后的换题延时。
     *
     * 做成可撤销的 Runnable（而不是 sleep / 固定 postDelayed 裸跑），
     * 这样收窗、重置计时、页面摘窗时都能 removeCallbacks 掉，
     * 不会出现「窗口已经没了还在后台换题」。
     */
    private val barTimeoutTask = Runnable {
        if (!barFired) return@Runnable
        RunLog.add("答题", "${quizTimeLimitMs / 1000} 秒未作答（${quizTimeLimitGrade} 年级），自动换下一题")
        onTimeout?.invoke()
    }
    private var longPressFired = false

    /** 上键短按计数环形缓冲（存 uptimeMillis），满 5 次且都在窗口内即触发 */
    private val upTapStamps = LongArray(UP_TAP_TRIGGER_COUNT)
    private var upTapCursor = 0

    /** 家长入口键按下的时刻（uptimeMillis），用于抬起时兜底判定长按 */
    private var pinKeyDownAt = 0L
    private val longPressTask = Runnable {
        longPressFired = true
        android.util.Log.i("QuizUiKey", "长按 3s 触发家长验证页")
        RunLog.add("入口", "长按遥控器菜单键 3 秒，已弹出家长验证页")
        onLongPressPin?.invoke()
    }

    private var elapsedTicker: Runnable? = null

    // ---------------------------------------------------------------- 血条 / 限时

    /** 题干背景上的血条（自绘 Drawable，宽度按进度铺满题干区） */
    private var timeBar: TimeBarBackground? = null

    /**
     * 本题实际使用的限时（毫秒）。
     *
     * 由 [render] 按当前这道题的年级刷新，[tickBar] 的进度分母与超时判定
     * 都用它；换题跨档时新值立刻生效，不会残留上一题的时长。
     */
    private var quizTimeLimitMs = TIME_LIMIT_GRADE_MID_MS

    /** 本题计时采用的年级（1~6），仅用于日志与自检定位 */
    private var quizTimeLimitGrade = 3

    /** 已打印过的进度里程碑（0/1/2/3/4 对应 0/25/50/75/100%），仅用于自检日志 */
    private var barMilestone = 0

    /**
     * 本题计时的绝对起点（uptimeMillis）。
     *
     * 进度一律用 `now - barStartUptimeMs - barFrozenMs` 现算，不再按 tick 累加增量：
     * 累加写法一旦漏 tick、被暂停打断或被重复 reset，进度就会永久落后，
     * 表现为「走了几秒就不动了」。
     */
    private var barStartUptimeMs = 0L

    /** 暂停期间累计的冻结时长（毫秒），恢复后从原进度接着走 */
    private var barFrozenMs = 0L


    /** 本次暂停起始时刻；0 表示当前不在暂停态 */
    private var barPauseStartMs = 0L

    /** 本题是否已经触发过超时回调，防止走满后每帧都换题 */
    private var barFired = false

    private var barTicker: Runnable? = null

    init {
        setBackgroundResource(R.drawable.bg_root)
        isFocusable = true
        isFocusableInTouchMode = true
        buildContent()
        buildPinPad()
        buildRevealLayer()
        startElapsedTicker()
    }

    // ------------------------------------------------------------------ 构建

    private fun buildContent() {
        contentRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            // 答题界面严格一屏：内容全部按剩余高度等分，永不出现滚动/下拉
            setPadding(0, 0, dp(12), 0)
            isScrollContainer = false
            isVerticalScrollBarEnabled = false
        }

        tipView = TextView(context).apply {
            setTextColor(context.compatColor(R.color.text_secondary))
            gravity = Gravity.CENTER_HORIZONTAL
            // 标题可能被家长改长：给两行 + 自适应字号，超宽就缩字，不省略号截断
            maxLines = 2
            autoSize(16, 22)
        }
        contentRoot.addView(tipView, lpMatchWrap())

        tagView = TextView(context).apply {
            setTextColor(context.compatColor(R.color.accent))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8), 0, 0)
            maxLines = 1
            autoSize(14, 18)
        }
        contentRoot.addView(tagView, lpMatchWrap())

        stemView = TextView(context).apply {
            setTextColor(context.compatColor(R.color.text_primary))
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER_HORIZONTAL
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(16), dp(6), dp(16), dp(10))
            maxLines = STEM_SOFT_MAX_LINES
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, STEM_MAX_SP.toFloat())
            // 血条已移到右侧「温馨小提示」卡片底部（见 buildHintCard），题干不再压线
        }
        contentRoot.addView(stemView, lpMatchWrap())

        // 选项区吃掉剩余高度，4 个选项等分，高度再紧也不会溢出到屏幕外
        optionArea = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isScrollContainer = false
        }
        contentRoot.addView(
            optionArea,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        for (i in 0 until OPTION_COUNT) {
            val tv = TextView(context).apply {
                id = View.generateViewId()
                setTextColor(context.compatColor(R.color.text_primary))
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_option)
                setPadding(dp(28), dp(8), dp(28), dp(8))
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                maxLines = OPTION_HARD_MAX_LINES
                setTextSize(TypedValue.COMPLEX_UNIT_SP, OPTION_MAX_SP.toFloat())
                val index = i
                setOnClickListener { select(index) }
                onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) lastFocusedOption = i
                }
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            if (i > 0) lp.topMargin = dp(10)
            optionArea.addView(tv, lp)
            optionViews.add(tv)
        }

        // 显式接好选项之间的上下焦点链。
        // 只靠系统按几何位置搜索时，一旦字号/内边距变化导致选项高度重算，
        // 部分电视 ROM 的焦点搜索会绕回第一项，表现为「按下键又跳回 A」。
        for (i in optionViews.indices) {
            if (i > 0) optionViews[i].nextFocusUpId = optionViews[i - 1].id
            if (i < optionViews.lastIndex) optionViews[i].nextFocusDownId = optionViews[i + 1].id
            // 左右键自指：选项是纵向一列，左右本无意义。若不显式指定，系统按几何位置
            // 搜索最近的可聚焦控件，会直接跳到右下角的「家长设置」齿轮——孩子误按一下
            // 左右键再按 OK，就落进家长 PIN 面板，表现就是「按 OK 答不了题」。
            optionViews[i].nextFocusLeftId = optionViews[i].id
            optionViews[i].nextFocusRightId = optionViews[i].id
        }

        // 答错提示：固定高度占位，出现/消失都不挤动上面的一屏布局
        feedbackView = TextView(context).apply {
            setTextColor(context.compatColor(R.color.danger))
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            autoSize(13, 18)
            visibility = View.INVISIBLE
        }
        val fbLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32))
        fbLp.topMargin = dp(6)
        contentRoot.addView(feedbackView, fbLp)

        footerHint = TextView(context).apply {
            setTextColor(context.compatColor(R.color.text_dim))
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            autoSize(11, 15)
            text = "遥控器上下键选择，OK 确认"
        }
        contentRoot.addView(footerHint, lpMatchWrap())

        buildHintCard()

        // 左侧答题区 : 右侧知识点提示卡 = 3 : 1.08，横向排布，仍严格一屏
        rootRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(56), dp(24), dp(56), dp(72))
            isScrollContainer = false
            isVerticalScrollBarEnabled = false
        }
        // 答题区外面再包一层 FrameLayout，给右下角的「家长设置」齿轮留一个绝对定位位子：
        // 齿轮浮在右下角，不参与纵向等分，所以不会把一屏布局撑破，也不会引起滚动。
        val leftWrap = FrameLayout(context)
        leftWrap.addView(
            contentRoot,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        buildSettingsButton()
        buildStudyExitButton()

        rootRow.addView(
            leftWrap,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3f)
        )

        // 遥控器可达性：最后一个选项按下键落到齿轮，齿轮按上键回到最后一个选项
        optionViews.lastOrNull()?.let { last ->
            last.nextFocusDownId = settingsBtn.id
            settingsBtn.nextFocusUpId = last.id
        }
        rootRow.addView(
            hintCard,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.08f).apply {
                leftMargin = dp(32)
            }
        )
        addView(
            rootRow,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // 齿轮挂在整窗最外层，直接贴窗口右下角；底部留出的 72dp 空白带专门给它，
        // 不压住左侧选项区也不压住右侧提示卡。
        addView(
            settingsBtn,
            LayoutParams(dp(56), dp(56), Gravity.END or Gravity.BOTTOM).apply {
                rightMargin = dp(8)
                bottomMargin = dp(8)
            }
        )

        // 「退出学霸模式」小胶囊贴在齿轮左侧，同样浮在窗口最外层，不参与一屏等分。
        // 只在学霸模式打开时显示（见 render），平时完全不可见也不抢焦点。
        addView(
            studyExitBtn,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.BOTTOM
            ).apply {
                rightMargin = dp(76)
                bottomMargin = dp(16)
            }
        )
    }

    /**
     * 学霸模式的「退出学霸模式」按钮（右下角，齿轮左边）。
     *
     * 点它先要家长 PIN：孩子自己点不掉，家长验完直接回到常规守护模式。
     */
    private fun buildStudyExitButton() {
        studyExitBtn = TextView(context).apply {
            id = View.generateViewId()
            text = "退出学霸模式"
            setTextColor(context.compatColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setBackgroundResource(R.drawable.bg_tip_chip)
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            contentDescription = "退出学霸模式"
            visibility = View.GONE
            setOnClickListener {
                onUserAction?.invoke()
                showPinPad(PinPurpose.EXIT_STUDY)
            }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate()
                    .scaleX(if (hasFocus) 1.06f else 1f)
                    .scaleY(if (hasFocus) 1.06f else 1f)
                    .setDuration(120L)
                    .start()
            }
        }
    }

    /**
     * 右侧知识点温馨小提示卡。
     *
     * 排版自上而下：色条标题 / 关联知识点胶囊（自动换行） / 细分隔线 / 引导语（垂直居中） / 鼓励语。
     * 知识点只交代考点与思路，不给答案；字号整体偏小，避免抢左侧题目。
     */
    private fun buildHintCard() {
        hintCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_tip_card)
            setPadding(dp(20), dp(18), dp(20), dp(16))
            isScrollContainer = false
            isVerticalScrollBarEnabled = false
        }

        // 标题行：强调色竖条 + 标题
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bar = View(context).apply { setBackgroundResource(R.drawable.bg_tip_bar) }
        headerRow.addView(bar, LinearLayout.LayoutParams(dp(4), dp(17)))
        hintTitleView = TextView(context).apply {
            text = "温馨小提示"
            setTextColor(context.compatColor(R.color.accent))
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            autoSize(12, 16)
        }
        headerRow.addView(
            hintTitleView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(10) }
        )
        hintCard.addView(headerRow, lpMatchWrap())

        hintCard.addView(
            thinDivider(),
            linearLp(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(12) }
        )

        // 小节标签
        val pointsLabel = TextView(context).apply {
            text = "本题关联知识点"
            setTextColor(context.compatColor(R.color.text_dim))
            includeFontPadding = false
            maxLines = 1
            autoSize(9, 11)
        }
        hintCard.addView(
            pointsLabel,
            lpMatchWrap().apply { topMargin = dp(12) }
        )

        // 知识点胶囊：横向排列，超出自动换行
        hintChips = FlowLayout(context).apply {
            setHGap(dp(6))
            setVGap(dp(7))
        }
        hintCard.addView(
            hintChips,
            lpMatchWrap().apply { topMargin = dp(8) }
        )

        hintCard.addView(
            thinDivider(),
            linearLp(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(14) }
        )

        // 引导语：剩余高度内自适应字号，垂直居中，短句时不至于全挤在顶部
        hintTextView = TextView(context).apply {
            setTextColor(context.compatColor(R.color.text_secondary))
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
            includeFontPadding = false
            maxLines = 8
            ellipsize = TextUtils.TruncateAt.END
            autoSize(12, 16)
        }
        hintCard.addView(
            hintTextView,
            linearLp(ViewGroup.LayoutParams.MATCH_PARENT, 0).apply {
                weight = 1f
                topMargin = dp(14)
            }
        )

        hintFooterView = TextView(context).apply {
            text = "答错别灰心，读懂提示再想想"
            setTextColor(context.compatColor(R.color.text_dim))
            includeFontPadding = false
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            autoSize(9, 11)
        }
        hintCard.addView(
            hintFooterView,
            lpMatchWrap().apply { topMargin = dp(10) }
        )

        // 累计答题统计：一行小字挂在提示卡最底部，跨重启保留，答题页每次判定后即时刷新
        statView = TextView(context).apply {
            text = "答题 0 次 · 答对 0 · 答错 0"
            setTextColor(context.compatColor(R.color.text_dim))
            includeFontPadding = false
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            autoSize(9, 11)
        }
        hintCard.addView(
            statView,
            lpMatchWrap().apply { topMargin = dp(4) }
        )

        // ------------------------------------------------------------ 限时边框进度
        // 边框进度条：沿卡片圆角外框顺时针走一圈，取代原来贴底的横线血条。
        // 用 LayerDrawable 叠两层：底层是无描边渐变底图（bg_tip_card_plain），
        // 上层是自绘的边框进度（轨道 + 进度），背景绘制在 padding 区，内容与内边距都不受影响。
        val cardBg = try {
            context.getDrawable(R.drawable.bg_tip_card_plain)
        } catch (t: Throwable) {
            null
        }
        val barDrawable = TimeBarBackground(
            strokePx = dp(BAR_STROKE_DP).toFloat(),
            cornerRadiusPx = dp(CARD_CORNER_DP).toFloat(),
            trackColor = context.compatColor(R.color.accent_dim),
            progressColor = context.compatColor(R.color.accent)
        ).also { timeBar = it }
        hintCard.background = if (cardBg != null) {
            android.graphics.drawable.LayerDrawable(arrayOf(cardBg, barDrawable))
        } else {
            barDrawable
        }
    }

    /**
     * 右下角「家长设置」入口：圆形齿轮按钮。
     *
     * - 触摸：直接点；遥控器：最后一个选项按「下」可落到这里，按 OK 进入；
     * - 点击后由宿主收掉答题窗并拉起家长设置页（进入后仍需家长 PIN）。
     */
    private fun buildSettingsButton() {
        settingsBtn = FrameLayout(context).apply {
            id = View.generateViewId()
            setBackgroundResource(R.drawable.bg_gear)
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            contentDescription = "家长设置"
            setOnClickListener {
                onUserAction?.invoke()
                onSettingsClick?.invoke()
            }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate()
                    .scaleX(if (hasFocus) 1.12f else 1f)
                    .scaleY(if (hasFocus) 1.12f else 1f)
                    .setDuration(120L)
                    .start()
            }
        }
        val icon = android.widget.ImageView(context).apply {
            setImageResource(R.drawable.ic_gear)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        settingsBtn.addView(
            icon,
            FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        )
    }

    /** 1dp 细分隔线，透明度压低，只做视觉分区 */
    private fun thinDivider(): View = View(context).apply {
        setBackgroundColor(context.compatColor(R.color.accent_dim))
        alpha = 0.5f
    }

    private fun linearLp(w: Int, h: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h)

    /** 按当前题的知识点重建胶囊标签（1~3 个） */
    private fun renderPoints(points: List<String>) {
        if (!::hintChips.isInitialized) return
        hintChips.removeAllViews()
        hintChips.visibility = if (points.isEmpty()) View.GONE else View.VISIBLE
        for (p in points) {
            val chip = TextView(context).apply {
                text = p
                setTextColor(context.compatColor(R.color.accent))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                includeFontPadding = false
                setPadding(dp(9), dp(4), dp(9), dp(4))
                setBackgroundResource(R.drawable.bg_tip_chip)
                // 单个知识点可能很长：允许折行，不截断
                maxLines = 2
            }
            hintChips.addView(chip)
        }
        // chip 宽度上限 = 卡片内容宽度，超出就折行而不是被省略号截掉
        hintChips.post {
            val maxW = if (hintChips.width > 0) {
                hintChips.width
            } else {
                resources.displayMetrics.widthPixels / 3
            }
            for (i in 0 until hintChips.childCount) {
                (hintChips.getChildAt(i) as? TextView)?.maxWidth = maxW
            }
        }
    }

    private fun buildPinPad() {
        pinPad = PinPadView(context)
        pinPad.visibility = View.GONE
        pinPad.layoutParams = LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        pinPad.onCancel = { hidePinPad() }
        pinPad.onVerified = {
            hidePinPad()
            val purpose = pinPurpose
            pinPurpose = PinPurpose.PARENT
            // 同一个 PIN 面板两种用途：退出学霸模式 / 进家长设置
            if (purpose == PinPurpose.EXIT_STUDY) onExitStudy?.invoke() else onLongPressPinVerified?.invoke()
        }
        addView(pinPad)
    }

    /** PIN 面板用途：家长设置入口，或退出学霸模式 */
    enum class PinPurpose { PARENT, EXIT_STUDY }

    private var pinPurpose = PinPurpose.PARENT

    /**
     * 点「退出学霸模式」后的回调：宿主负责关掉学霸模式并恢复守护。
     * 需要家长 PIN，避免孩子自己关掉。
     */
    var onExitStudy: (() -> Unit)? = null

    /** PIN 校验通过后的回调（解除本轮） */
    var onLongPressPinVerified: (() -> Unit)? = null

    // ------------------------------------------------------------ 答错讲解层

    /**
     * 答错讲解层构建：半透明遮罩 + 居中卡片，覆盖在题目之上，不参与一屏等分计算，
     * 所以不会挤压题干/选项，也不会引起任何滚动。
     */
    private fun buildRevealLayer() {
        revealLayer = FrameLayout(context).apply {
            setBackgroundColor(context.compatColor(R.color.mask))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_reveal)
            setPadding(dp(36), dp(26), dp(36), dp(22))
            isFocusable = true
            isScrollContainer = false
            isVerticalScrollBarEnabled = false
        }

        revealTitleView = TextView(context).apply {
            text = "答错了，看看怎么想"
            setTextColor(context.compatColor(R.color.danger))
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, REVEAL_SP_TITLE)
            includeFontPadding = false
            maxLines = 2
        }
        card.addView(revealTitleView, lpMatchWrap().apply { bottomMargin = dp(14) })

        revealChosenView = TextView(context).apply {
            setTextColor(context.compatColor(R.color.danger))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, REVEAL_SP_CHOSEN)
            maxLines = REVEAL_CHOSEN_MAX_LINES
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        card.addView(revealChosenView, lpMatchWrap().apply { bottomMargin = dp(6) })

        revealCorrectView = TextView(context).apply {
            setTextColor(context.compatColor(R.color.accent))
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, REVEAL_SP_CORRECT)
            maxLines = REVEAL_CHOSEN_MAX_LINES
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        card.addView(revealCorrectView, lpMatchWrap().apply { bottomMargin = dp(14) })

        card.addView(View(context).apply {
            setBackgroundColor(context.compatColor(R.color.bg_card_light))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { bottomMargin = dp(14) })

        revealExplainView = TextView(context).apply {
            setTextColor(context.compatColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, REVEAL_SP_EXPLAIN)
            setLineSpacing(dp(4).toFloat(), 1f)
            maxLines = REVEAL_EXPLAIN_MAX_LINES
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        card.addView(revealExplainView, lpMatchWrap().apply { bottomMargin = dp(16) })

        revealFooterView = TextView(context).apply {
            setTextColor(context.compatColor(R.color.text_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, REVEAL_SP_FOOTER)
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            includeFontPadding = false
        }
        card.addView(revealFooterView, lpMatchWrap())

        revealCard = card
        revealLayer.addView(
            card,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        addView(
            revealLayer,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    /**
     * 揭示答错原因：错在哪、正确是什么、为什么。
     *
     * 展示时长按解析长度自适应（解析越长给的时间越多），期间锁住选项、吞掉确认键；
     * **不提供按键跳过**，到点才自动进入下一题（防连按 OK 蒙对答案）。
     */
    fun revealWrong(
        question: Question,
        order: List<Int>,
        chosenDisplayIndex: Int,
        correctDisplayIndex: Int,
        onDone: () -> Unit
    ) {
        finishReveal(deliver = false)

        val chosenOriginal = order.getOrNull(chosenDisplayIndex)
        val correctOriginal = order.getOrNull(correctDisplayIndex)
        val chosenText = chosenOriginal?.let { question.options.getOrNull(it) }.orEmpty()
        val correctText = correctOriginal?.let { question.options.getOrNull(it) }.orEmpty()
        val chosenLabel = if (chosenOriginal == null) "—" else "${'A' + chosenDisplayIndex}. $chosenText"
        val correctLabel = if (correctOriginal == null) "—" else "${'A' + correctDisplayIndex}. $correctText"

        val explain = question.explain.ifBlank {
            "正确答案是“$correctText”，回到题干把关键词圈出来再判断一次。"
        }

        revealChosenView.text = "✗ 你选的是：$chosenLabel"
        revealCorrectView.text = "✓ 正确答案：$correctLabel"
        revealExplainView.text = "解析：$explain"

        val holdMs = when {
            explain.length <= 20 -> 6000L
            explain.length <= 40 -> 8000L
            else -> 10000L
        }

        // 卡片宽度按屏幕宽度取比例（不写死 dp，TV 各密度下都不过宽/过窄）
        val w = if (revealLayer.width > 0) revealLayer.width else resources.displayMetrics.widthPixels
        val side = (w * 0.16f).toInt()
        (revealCard.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.leftMargin = side
            it.rightMargin = side
            revealCard.layoutParams = it
        }
        // 防蒙题：讲解期间不提供按键跳过，只能等满时长自动进入下一题
        revealFooterView.text = "请读完解析，${holdMs / 1000} 秒后自动进入下一题"

        // 选项就地着色：选错的标红、正确的标绿，孩子一眼能对上
        highlightOptions(chosenDisplayIndex, correctDisplayIndex)

        // 记住讲完要把焦点还回哪个选项（否则遥控器会失去焦点、按上下键没反应）
        val focusedNow = optionViews.indexOfFirst { it.isFocused }
        revealFocusBack = if (focusedNow >= 0) focusedNow else chosenDisplayIndex.coerceIn(0, optionViews.lastIndex)

        revealDone = onDone
        revealOpen = true
        feedbackView.visibility = View.INVISIBLE
        revealLayer.visibility = View.VISIBLE
        revealLayer.requestFocus()
        // 卡片显示出来后按真实可用高度校正字号：解析再长也不越界、不截断
        revealLayer.post { fitReveal() }

        handler.removeCallbacks(revealTask)
        handler.postDelayed(revealTask, holdMs)
    }

    /**
     * 讲解卡片整体高度自适应：以卡片真实宽度量出「标题 + 错选 + 正确答案 + 解析 + 脚注」
     * 的完整高度，超出可用高度就整体按比例缩字号，直到刚好放下。
     * 这样无论 720p / 1080p / 4K，字号始终跟着界面等比走，且不会被截断。
     */
    private fun fitReveal() {
        if (!revealOpen || revealLayer.height <= 0) return
        val w = revealCard.width
        if (w <= 0) return
        val avail = revealLayer.height - dp(20)
        if (avail <= 0) return

        var ratio = 1f
        while (ratio > REVEAL_MIN_RATIO && revealHeightAt(w, ratio) > avail) {
            ratio -= 0.05f
        }
        applyRevealRatio(ratio)
    }

    /** 给定缩放比，估算讲解卡片渲染后的总高度 */
    private fun revealHeightAt(cardWidth: Int, ratio: Float): Int {
        val innerW = (cardWidth - revealCard.paddingLeft - revealCard.paddingRight).coerceAtLeast(1)
        var h = revealCard.paddingTop + revealCard.paddingBottom
        h += measure(revealTitleView.text?.toString().orEmpty(), revealTitleView, REVEAL_SP_TITLE * ratio, innerW, 2).second + dp(14)
        h += measure(revealChosenView.text?.toString().orEmpty(), revealChosenView, REVEAL_SP_CHOSEN * ratio, innerW, REVEAL_CHOSEN_MAX_LINES).second + dp(6)
        h += measure(revealCorrectView.text?.toString().orEmpty(), revealCorrectView, REVEAL_SP_CORRECT * ratio, innerW, REVEAL_CHOSEN_MAX_LINES).second + dp(14)
        h += dp(1) + dp(14)
        h += measure(revealExplainView.text?.toString().orEmpty(), revealExplainView, REVEAL_SP_EXPLAIN * ratio, innerW, REVEAL_EXPLAIN_MAX_LINES).second + dp(16)
        h += measure(revealFooterView.text?.toString().orEmpty(), revealFooterView, REVEAL_SP_FOOTER * ratio, innerW, 1).second
        return h
    }

    private fun applyRevealRatio(ratio: Float) {
        revealTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, REVEAL_SP_TITLE * ratio)
        revealChosenView.setTextSize(TypedValue.COMPLEX_UNIT_SP, REVEAL_SP_CHOSEN * ratio)
        revealCorrectView.setTextSize(TypedValue.COMPLEX_UNIT_SP, REVEAL_SP_CORRECT * ratio)
        revealExplainView.setTextSize(TypedValue.COMPLEX_UNIT_SP, REVEAL_SP_EXPLAIN * ratio)
        revealFooterView.setTextSize(TypedValue.COMPLEX_UNIT_SP, REVEAL_SP_FOOTER * ratio)
    }

    private fun highlightOptions(chosenDisplayIndex: Int, correctDisplayIndex: Int) {
        for (i in optionViews.indices) {
            val color = when (i) {
                correctDisplayIndex -> R.color.accent
                chosenDisplayIndex -> R.color.danger
                else -> R.color.text_primary
            }
            optionViews[i].setTextColor(context.compatColor(color))
        }
    }

    /**
     * 答错讲解层是否正在显示。
     *
     * 页面 onResume / 换题回调都可能触发一次 render()，而 render() 会先关掉讲解层。
     * 孩子按 HOME 再回来、或系统弹层带来一次 onResume 时，讲解就被这句
     * finishReveal 直接吃掉——题目没换、讲解消失，孩子只看到原题。
     * 宿主 refresh() 前先问这个，讲解期间不重绘。
     */
    fun isRevealing(): Boolean = revealOpen

    /**
     * 刷新提示卡底部的累计答题统计。
     *
     * 数据源是 [com.kmika.tvquiz.core.Settings] 的 `stat_correct` / `stat_wrong`（写在
     * tvquiz_settings 里，跨进程重启保留），这里只负责把数字画出来：
     * 判题后由宿主调一次，换题 render 时再调一次，保证显示永远跟存储一致。
     */
    fun refreshStats() {
        if (!::statView.isInitialized) return
        val correct = com.kmika.tvquiz.core.Settings.stat("stat_correct")
        val wrong = com.kmika.tvquiz.core.Settings.stat("stat_wrong")
        // 答题次数 = 答对 + 答错（超时未作答按题库设计不计数，故不参与求和）
        statView.text = "答题 ${correct + wrong} 次 · 答对 $correct · 答错 $wrong"
    }

    /**
     * 讲解层被 OK 关闭后，把「同一次按键残留的 UP」吃掉。
     *
     * 为什么必须由宿主 Activity 调：讲解层一关，焦点立刻还给选项 TextView，
     * 剩下的 UP 由 DecorView 直接投给那个选项，根本不经过本 View 的 dispatchKeyEvent，
     * 于是 View.onKeyUp 触发 performClick → 孩子没选也被判一次作答。
     * 只有 Activity.dispatchKeyEvent 这一层能保证拦到它。
     *
     * @return true 表示这次事件已被消费，宿主应直接吞掉
     */
    fun consumeConfirmUpIfPending(event: KeyEvent): Boolean {
        if (!swallowCenterUpForReveal) return false
        val isConfirm = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            event.keyCode == KeyEvent.KEYCODE_ENTER
        if (event.action == KeyEvent.ACTION_UP && isConfirm) {
            swallowCenterUpForReveal = false
            return true
        }
        // 有的 ROM 只发 DOWN 不发 UP：600ms 后自动失效，避免标记长期残留吞掉正常作答
        if (event.action == KeyEvent.ACTION_DOWN &&
            android.os.SystemClock.uptimeMillis() - revealClosedAtMs > 600L
        ) {
            swallowCenterUpForReveal = false
        }
        return false
    }

    private fun finishReveal(deliver: Boolean) {
        handler.removeCallbacks(revealTask)
        if (!revealOpen) return
        revealOpen = false
        revealLayer.visibility = View.GONE
        for (v in optionViews) v.setTextColor(context.compatColor(R.color.text_primary))
        if (optionViews.isNotEmpty()) {
            // 讲解结束把焦点还回「孩子错选的那一项」，方便他接着按上下键比较
            val idx = revealFocusBack.coerceIn(0, optionViews.lastIndex)
            lastFocusedOption = idx
            // 页面已经不可见（切后台 / 正在收窗）时不抢焦点，只记索引，
            // 等 render 的 post 在可见状态下再落焦，避免 ROM 做一次焦点重排把画面闪一下
            if (isAttachedToWindow && windowVisibility == View.VISIBLE) {
                optionViews[idx].requestFocus()
            }
        }
        val cb = revealDone
        revealDone = null
        if (deliver) cb?.invoke()
    }

    // ------------------------------------------------------------------ 渲染

    fun render(question: Question, order: List<Int>, wrongCount: Int, flashWrong: Boolean) {
        finishReveal(deliver = false)
        // 换到新题：先按本题年级定好时限（跨档立即生效），再把血条归零重走
        applyTimeLimitFor(question)
        resetQuizTimer()
        // 统计跟存储保持一致：跨重启、设置页清零后换题都会自动纠正显示
        refreshStats()
        val tip = com.kmika.tvquiz.core.Settings.tipTitle
        val studyOn = com.kmika.tvquiz.core.Settings.studyMode
        // 学霸模式不是「答对就放行」，而是答对接着下一题，顶部提示必须换成对应说法
        tipView.text = when {
            tip.isNotBlank() -> tip
            studyOn -> "学霸模式：答对进入下一题，连答不停"
            else -> context.getString(R.string.quiz_default_title)
        }
        tagView.text = question.tagLine()
        stemView.text = question.stem
        renderPoints(question.knowledgePoints())
        hintTextView.text = question.hintText()

        for (i in 0 until OPTION_COUNT) {
            val originalIndex = order.getOrNull(i) ?: i
            val text = question.options.getOrNull(originalIndex) ?: ""
            val label = "${'A' + i}. $text"
            optionViews[i].text = label
            optionViews[i].contentDescription = label
            optionViews[i].setTextColor(context.compatColor(R.color.text_primary))
        }

        if (flashWrong) {
            showFeedback("答错啦，看看解析再继续" + if (wrongCount > 1) "（已连错 ${wrongCount} 次）" else "")
        } else {
            feedbackView.visibility = View.INVISIBLE
        }

        stemHeightRatio = STEM_HEIGHT_RATIO
        // 学霸模式：右下角显示「退出学霸模式」，遥控器下键先落到它，再往右能到齿轮
        val study = com.kmika.tvquiz.core.Settings.studyMode
        if (::studyExitBtn.isInitialized) {
            studyExitBtn.visibility = if (study) View.VISIBLE else View.GONE
            optionViews.lastOrNull()?.nextFocusDownId =
                if (study) studyExitBtn.id else settingsBtn.id
            if (study) {
                studyExitBtn.nextFocusRightId = settingsBtn.id
                settingsBtn.nextFocusLeftId = studyExitBtn.id
            } else {
                // 退出学霸模式后必须把齿轮的左焦点链复位回选项区，
                // 否则它仍指向已 GONE 的「退出学霸」按钮，部分 ROM 会把焦点绕回第一项
                settingsBtn.nextFocusLeftId = optionViews.lastOrNull()?.id ?: View.NO_ID
            }
        }
        scheduleFit()

        // 换题后焦点处理：不抢回第一项，但也绝不能把焦点丢在无处可动的地方。
        // 焦点已在选项 / 齿轮 / 学霸退出 / PIN 面板 / 讲解层上时完全不动；
        // 其余情况（没有焦点、焦点落在 QuizUi 自身或不可交互容器上）落回上次停留的选项。
        val keep = optionViews.indexOfFirst { it.isFocused }
            .takeIf { it >= 0 } ?: lastFocusedOption
        optionViews.firstOrNull()?.post { ensureOptionFocus(keep) }
    }

    /**
     * 焦点兜底：保证答题区始终有一个选项能被方向键推动。
     *
     * 触发场景（三种都会表现为「遥控器上下键完全推不动」）：
     * 1) 首次渲染时窗口焦点尚未到位，requestFocus 失败后再没人纠正；
     * 2) 讲解层隐藏 / PIN 面板收起后，系统把焦点回收给父容器或 QuizUi 自身；
     * 3) 部分电视 ROM 在窗口重新获焦时不恢复子 View 焦点。
     *
     * 只在该落焦的时候动手：焦点已在明确的可交互控件上一律不打扰，
     * 避免又把焦点无条件抢回第一项。
     */
    fun ensureOptionFocus(preferIndex: Int = lastFocusedOption) {
        if (optionViews.isEmpty()) return
        // 页面不可见时不抢焦点：部分 ROM 会因这次 requestFocus 触发焦点重排、画面闪一下
        if (!isAttachedToWindow || windowVisibility != View.VISIBLE) return
        if (pinPad.visibility == View.VISIBLE || revealOpen) return
        val holder = findFocus()
        val holderIsInteractive = holder != null && (
            optionViews.any { it === holder } ||
                (::settingsBtn.isInitialized && holder === settingsBtn) ||
                (::studyExitBtn.isInitialized && holder === studyExitBtn)
            )
        if (holderIsInteractive) return
        optionViews.getOrNull(preferIndex.coerceIn(0, optionViews.lastIndex))?.requestFocus()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        // 窗口重新拿到焦点时补一次兜底：老 ROM 常在这里丢掉子 View 的焦点，
        // 丢掉之后所有方向键都推不动，且再也没有 render 来纠正。
        if (hasWindowFocus) post { ensureOptionFocus() }
    }

    fun showFeedback(text: String, holdMs: Long = DEFAULT_FEEDBACK_MS) {
        feedbackView.text = text
        feedbackView.visibility = View.VISIBLE
        handler.removeCallbacks(hideFeedbackTask)
        handler.postDelayed(hideFeedbackTask, holdMs)
    }

    private val hideFeedbackTask = Runnable { feedbackView.visibility = View.INVISIBLE }

    // -------------------------------------------------------------- 字号自适应

    private var fitScheduled = false
    private var currentStemSp = STEM_MAX_SP
    private var currentOptionSp = OPTION_MAX_SP
    /** 题干区高度预算占比：空间紧张时会自动让位给选项区 */
    private var stemHeightRatio = STEM_HEIGHT_RATIO

    /** 布局稳定后再算一次：此时各 View 的宽高才是真实可用空间 */
    private fun scheduleFit() {
        if (fitScheduled) return
        fitScheduled = true
        post {
            fitScheduled = false
            fitText()
        }
    }

    /**
     * 按真实可用高度反推字号：
     * 1) 题干先限定在内容区 30% 高度以内、最多 3 行；
     * 2) 再用剩下的选项区高度去试选项字号，从 26sp 逐级下探直到四块都能完整放下；
     * 3) 选项高度按各自需要的行数分配（行数多的高），避免统一等分时两行选项被单行选项挤掉。
     */
    /**
     * 按真实可用高度反推字号：
     * 1) 题干先按内容区高度预算试字号，字数多就自动缩字、行数随之增加；
     * 2) 再用剩下的选项区高度试选项字号：优先「四行等高」，放不下再按行数分配；
     * 3) 都放不下时逐级让出题干高度预算，保证文字不压扁、不出现大小不一。
     */
    private fun fitText() {
        if (contentRoot.width <= 0 || contentRoot.height <= 0) return
        val stem = stemView.text?.toString().orEmpty()
        if (stem.isNotEmpty()) fitStem(stem)
        val optionsOk = fitOptions()
        // 极端窄屏/高密度下选项区高度不足：逐级压缩题干高度预算，把这个空间让给选项，
        // 保证文字永远不被压扁。每次让出一档后等一帧重新量测，最多让 3 档。
        if (!optionsOk && stemHeightRatio > 0.135f) {
            stemHeightRatio = (stemHeightRatio - 0.06f).coerceAtLeast(0.12f)
            post { fitText() }
        }
    }

    /**
     * 题干字号自适应。
     *
     * 以前的写法是「先按 3 行算，放不下就省字号」，题干一长会被截成省略号；
     * 现在允许行数随字数增长（最多 [STEM_SOFT_MAX_LINES] 行），在高度预算内
     * 从 [STEM_MAX_SP] 逐档下探，找到「放得下且行数不再溢出」的最大字号，
     * 所以长题干只是字变小，不会丢字、不会把选项区挤扁。
     */
    private fun fitStem(text: String) {
        // 还没量到真实宽度时先不算，等 onSizeChanged 触发的下一轮再自适应
        if (stemView.width <= 0) return
        val w = (stemView.width - stemView.paddingLeft - stemView.paddingRight).coerceAtLeast(1)
        val maxH = (contentRoot.height * stemHeightRatio).toInt()
        val padV = stemView.paddingTop + stemView.paddingBottom

        var sp = STEM_MAX_SP
        var lines = STEM_SOFT_MAX_LINES
        var fits = false
        while (sp >= STEM_MIN_SP) {
            val m = measure(text, stemView, sp.toFloat(), w, Int.MAX_VALUE)
            if (m.first <= STEM_SOFT_MAX_LINES && m.second + padV <= maxH) {
                lines = m.first.coerceAtLeast(1)
                fits = true
                break
            }
            sp--
        }
        if (!fits) {
            // 最小字号仍放不下（超长极端题）：行数封顶，最后才用省略号兜底
            sp = STEM_MIN_SP
            lines = STEM_SOFT_MAX_LINES
        }

        val truncated = lines >= STEM_SOFT_MAX_LINES &&
            measure(text, stemView, sp.toFloat(), w, Int.MAX_VALUE).first > lines

        if (currentStemSp != sp) {
            currentStemSp = sp
            stemView.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp.toFloat())
        }
        if (stemView.maxLines != lines) stemView.maxLines = lines
        val targetEllipsize = if (truncated) TextUtils.TruncateAt.END else null
        if (stemView.ellipsize !== targetEllipsize) stemView.ellipsize = targetEllipsize
        // 题干高度变化会重排选项区，等一帧后再按新的剩余高度算选项
        stemView.post { fitOptions() }
    }

    /**
     * 选项字号自适应。
     *
     * 第一轮：四行等高 + 统一字号（视觉最整齐），从 [OPTION_MAX_SP] 下探到能放下为止；
     * 第二轮：有超长选项导致等高放不下时，改为按各自行数分配高度，字号继续下探；
     * 最后才压缩垂直内边距、再不行才允许省略号——任何分辨率下都不会把文字压成一条线。
     */
    private fun fitOptions(): Boolean {
        val areaH = optionArea.height
        val areaW = optionArea.width
        val first = optionViews.firstOrNull() ?: return true
        if (areaH <= 0 || areaW <= 0) return true

        val gap = dp(OPTION_GAP_DP) * (OPTION_COUNT - 1)
        val avail = areaH - gap
        if (avail <= 0) return false
        val textW = (areaW - first.paddingLeft - first.paddingRight).coerceAtLeast(1)
        val slot = avail / OPTION_COUNT
        val padV = dp(OPTION_PAD_V_DP)
        val texts = Array(OPTION_COUNT) { optionViews[it].text?.toString().orEmpty() }

        // 第一轮：等高 + 统一字号
        var sp = currentFitMaxSp()
        while (sp >= OPTION_MIN_SP) {
            var ok = true
            for (i in 0 until OPTION_COUNT) {
                val m = measure(texts[i], optionViews[i], sp.toFloat(), textW, Int.MAX_VALUE)
                if (m.first > OPTION_SOFT_MAX_LINES || m.second + padV > slot) {
                    ok = false
                    break
                }
            }
            if (ok) {
                applyOptionStyle(sp, padV, weights = null, ellipsize = false)
                currentOptionSp = sp
                return true
            }
            sp--
        }

        // 第二轮：按行数分配高度
        val lines = IntArray(OPTION_COUNT) { 1 }
        var pad = padV
        var fallbackSp = currentFitMaxSp()
        var fits = false
        fit@ while (true) {
            var need = 0
            var maxLines = 0
            for (i in 0 until OPTION_COUNT) {
                val m = measure(texts[i], optionViews[i], fallbackSp.toFloat(), textW, Int.MAX_VALUE)
                lines[i] = m.first.coerceIn(1, OPTION_SOFT_MAX_LINES)
                need += m.second + pad
                maxLines = maxOf(maxLines, m.first)
            }
            if (need <= avail && maxLines <= OPTION_SOFT_MAX_LINES) {
                fits = true
                break@fit
            }
            if (fallbackSp > OPTION_MIN_SP) {
                fallbackSp--
                continue@fit
            }
            if (pad > 0) {
                pad = (pad * 0.7f).toInt().coerceAtLeast(0)
                continue@fit
            }
            break@fit
        }
        applyOptionStyle(fallbackSp, pad, weights = lines, ellipsize = !fits)
        currentOptionSp = fallbackSp
        return fits
    }

    private fun applyOptionStyle(sp: Int, padV: Int, weights: IntArray?, ellipsize: Boolean) {
        val px = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, sp.toFloat(), resources.displayMetrics
        )
        val targetEllipsize = if (ellipsize) TextUtils.TruncateAt.END else null
        for (i in 0 until OPTION_COUNT) {
            val v = optionViews[i]
            if (v.textSize != px) v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp.toFloat())
            if (v.maxLines != OPTION_SOFT_MAX_LINES) v.maxLines = OPTION_SOFT_MAX_LINES
            if (v.ellipsize !== targetEllipsize) v.ellipsize = targetEllipsize
            val half = padV / 2
            if (v.paddingTop != half) {
                v.setPadding(v.paddingLeft, half, v.paddingRight, half)
            }
            val lp = v.layoutParams as? LinearLayout.LayoutParams ?: continue
            val weight = weights?.get(i)?.coerceAtLeast(1)?.toFloat() ?: 1f
            if (lp.height != 0 || lp.weight != weight) {
                lp.height = 0
                lp.weight = weight
                v.layoutParams = lp
            }
        }
    }

    /** 选项字号上限：仅在「界面被压缩得很窄」时才低于基准上限，保持等比观感 */
    private fun currentFitMaxSp(): Int = OPTION_MAX_SP

    /** 用与 TextView 一致的换行规则量出「行数 + 实际渲染高度」 */
    private fun measure(text: String, tv: TextView, sp: Float, width: Int, maxLines: Int): Pair<Int, Int> {
        if (text.isEmpty()) return 1 to 0
        val paint = TextPaint(tv.paint)
        paint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics
        )
        val widthPx = width.coerceAtLeast(1)
        val spacingMult = tv.lineSpacingMultiplier.coerceAtLeast(1f)
        val spacingAdd = tv.lineSpacingExtra
        // StaticLayout.Builder 是 API 23 才有的；API 22（Android 5.1.1 老电视）
        // 退回旧的构造器，再手动按 maxLines 截断行数。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            @Suppress("DEPRECATION")
            val legacy = StaticLayout(
                text, 0, text.length, paint, widthPx,
                Layout.Alignment.ALIGN_NORMAL, spacingMult, spacingAdd, false
            )
            val lines = if (maxLines in 1 until legacy.lineCount) maxLines else legacy.lineCount
            val height = if (lines < legacy.lineCount) legacy.getLineBottom(lines - 1) else legacy.height
            return lines to height
        }
        val layout = StaticLayout.Builder
            .obtain(text, 0, text.length, paint, widthPx)
            .setMaxLines(maxLines)
            .setIncludePad(false)
            .setLineSpacing(spacingAdd, spacingMult)
            .build()
        return layout.lineCount to layout.height
    }


    private fun select(index: Int) {
        if (pinPad.visibility == View.VISIBLE || revealOpen) return
        // 讲解刚被 OK 关掉的那一瞬，同一次按键的残留事件不许判作答
        if (android.os.SystemClock.uptimeMillis() < selectBlockedUntilMs) return
        onSelect?.invoke(index)
    }

    // ------------------------------------------------------------------ PIN

    fun showPinPad(purpose: PinPurpose = PinPurpose.PARENT) {
        android.util.Log.d("QuizUiKey", "showPinPad 执行 purpose=$purpose")
        pinPurpose = purpose
        finishReveal(deliver = false)
        pinPad.reset()
        // PIN 面板顶部标题随用途变化，家长一眼知道自己在验什么
        pinPad.setPrompt(if (purpose == PinPurpose.EXIT_STUDY) "输入家长密码退出学霸模式" else null)
        pinPad.visibility = View.VISIBLE
        rootRow.visibility = View.GONE
        pinPad.requestPinFocus()
    }

    fun hidePinPad() {
        pinPad.visibility = View.GONE
        rootRow.visibility = View.VISIBLE
        // 关闭 PIN 面板后回到进来之前停留的选项，而不是一律弹回 A 项
        optionViews.getOrNull(lastFocusedOption.coerceIn(0, optionViews.lastIndex.coerceAtLeast(0)))?.requestFocus()
    }

    fun isPinPadShowing(): Boolean = pinPad.visibility == View.VISIBLE

    // ------------------------------------------------------------- 上键五次入口

    /**
     * 焦点是否还能再往上走。
     *
     * 只有「已经在最顶上、上键推不动」时才算一次隐藏入口计数，这样孩子在选项间
     * 正常按上键时（焦点会移动）不会被记进窗口，避免误触。
     */
    private fun canStillMoveUp(): Boolean {
        // 讲解层盖在选项之上，上键不会移动焦点
        if (revealOpen) return false
        val focused = findFocus() ?: return false
        val up = try {
            focused.focusSearch(View.FOCUS_UP)
        } catch (t: Throwable) {
            null
        }
        return up != null && up !== focused && up !== this
    }

    /**
     * 宿主（Activity.dispatchKeyEvent）转发上键短按。
     *
     * 方向键会被选项 View 消费，View 级分发生收不到，只有宿主层能稳定统计。
     */
    fun noteUpTapFromHost() {
        if (isPinPadShowing()) return
        countUpTapForPin()
    }

    /** 上键短按计一次；900ms 内累计满 5 次唤出家长验证页。 */
    private fun countUpTapForPin() {
        val now = android.os.SystemClock.uptimeMillis()
        if (canStillMoveUp()) {
            // 这一下是正常导航：清空历史计数，避免几次导航 + 几次顶格按键拼够 5 次
            resetUpTaps()
            return
        }
        upTapStamps[upTapCursor] = now
        upTapCursor = (upTapCursor + 1) % UP_TAP_TRIGGER_COUNT
        var inWindow = 0
        for (stamp in upTapStamps) {
            if (stamp > 0L && now - stamp <= UP_TAP_WINDOW_MS) inWindow++
        }
        if (inWindow >= UP_TAP_TRIGGER_COUNT) {
            resetUpTaps()
            android.util.Log.i("QuizUiKey", "上键短按 5 次触发家长验证页")
            RunLog.add("入口", "遥控器上键短按 5 次，已弹出家长验证页")
            onLongPressPin?.invoke()
        }
    }

    private fun resetUpTaps() {
        java.util.Arrays.fill(upTapStamps, 0L)
        upTapCursor = 0
    }

    // ------------------------------------------------------------------ 按键

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) onUserAction?.invoke()
        // 始终消费触摸：不让任何手势（含边缘下拽）穿透到下层应用或系统栏区域
        super.dispatchTouchEvent(ev)
        return true
    }

    // ------------------------------------------------------------------ 全屏锁定

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyFullscreenLock()
    }

    override fun onDetachedFromWindow() {
        // 讲解倒计时会在不可见时每秒自我重投一次；视图一旦从窗口摘下来，
        // 这个轮询就没有意义了，必须在这里掐掉，避免离开页面后还在空转。
        handler.removeCallbacks(revealTask)
        // 宿主销毁路径：满圈定格的换题延时、血条 ticker 一并撤，
        // 否则 handler 仍持有本 View，会在收窗后触发一次换题
        handler.removeCallbacks(barTimeoutTask)
        stopBarTicker()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyGestureExclusion(w, h)
        scheduleFit()
    }

    /** 沉浸式全屏：隐藏状态栏/导航栏，并禁用手势下滑唤出 */
    private fun applyFullscreenLock() {
        @Suppress("DEPRECATION")
        systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // overlay 窗口拿不到 controller，此处只对 Activity 生效
            windowInsetsController?.let { c ->
                c.hide(android.view.WindowInsets.Type.systemBars())
                // 不允许靠顶部下滑"临时唤出"状态栏
                c.systemBarsBehavior =
                    android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        if (width > 0 && height > 0) applyGestureExclusion(width, height)
    }

    /** 全屏吃掉系统手势区，避免上滑/下滑被系统当作导航或通知栏手势 */
    private fun applyGestureExclusion(w: Int, h: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || w <= 0 || h <= 0) return
        try {
            systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, w, h))
        } catch (t: Throwable) {
            // 个别 ROM 不支持，忽略
        }
    }

    /** 顶住系统栏 insets，保证内容按整屏计算，不被状态栏挤压 */
    override fun onApplyWindowInsets(insets: android.view.WindowInsets?): android.view.WindowInsets? {
        super.onApplyWindowInsets(insets)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.view.WindowInsets.CONSUMED
        } else {
            @Suppress("DEPRECATION")
            insets?.consumeSystemWindowInsets()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isPinEntryKey(event.keyCode)) {
            android.util.Log.d(
                "QuizUiKey",
                "家长入口键 key=${event.keyCode} act=${event.action} rep=${event.repeatCount}"
            )
        }
        if (event.action == KeyEvent.ACTION_DOWN) onUserAction?.invoke()

        // 讲解层刚被 OK 关掉：同一次按键的 UP 必须吞掉，否则会落到选项上触发一次假作答
        if (consumeConfirmUpIfPending(event)) return true

        if (pinPad.visibility == View.VISIBLE) {
            // PIN 面板自己处理按键，只拦 BACK 退出面板
            if ((event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) &&
                event.action == KeyEvent.ACTION_DOWN
            ) {
                hidePinPad()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // 隐藏入口②：上键短按 5 次。计数已上移到 QuizPageActivity.dispatchKeyEvent：
        // 焦点落在选项 View 上时，方向键会被子 View 直接消费，根本冒泡不到这里，
        // 导致「上键连按 5 次」在真实答题界面里点不动家长页。

        // 答题区只认上下键：焦点停在选项上时，左右键一律吞掉。
        // 纵向四个选项本来就没有左右可去的地方，一旦放行，系统会按几何位置把焦点送到
        // 右下角「家长设置」齿轮：孩子按一下右键、再按 OK，看到的就是家长 PIN 面板——
        // 这是「按 OK 无法答题」的第二个根因（与上锁无关，非 owner 态同样复现）。
        if ((event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            val holder = findFocus()
            if (holder != null && optionViews.any { it === holder }) return true
        }

        // 方向键兜底自愈：焦点被系统丢掉（落在 QuizUi 自身或某个不可交互容器上）时，
        // 所有方向键都推不动、界面上也看不到任何高亮。这里先把焦点还给选项，
        // 并吞掉这一次按键，避免出现「怎么按都没反应」的死界面。
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
        ) {
            val holder = findFocus()
            if (holder == null || holder === this) {
                ensureOptionFocus()
                if (findFocus() !== holder) return true
            }
        }

        if (revealOpen) {
            // 讲解答错原因期间彻底封口：**不提供任何按键跳过**。
            // 确认键的 DOWN 与 UP 一律吞掉（历史上这里是「DOWN 直接换题」，孩子连按 OK
            // 就能一路跳过解析，最终撞到答案是 A 的题蒙对，所以整条路径移除）；
            // 其它按键同样吞掉，避免遥控器游走到选项。换题只由 revealTask 到点触发。
            // 长按 MENU / BACK 仍留给家长 PIN 出口。
            // 但按键不能完全静默：屏幕一动不动会被当成「遥控器坏了 / 应用卡死」，
            // 孩子会连按十几下，然后家长反馈「OK 键失灵」。这里给一次轻提示。
            val confirmDown = event.action == KeyEvent.ACTION_DOWN &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                    event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (confirmDown) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastRevealHintAt > 1_500L) {
                    lastRevealHintAt = now
                    showFeedback("看完解析自动进入下一题", 1_200L)
                    android.util.Log.d("QuizUi", "讲解中按下确认键：提示「稍候自动换题」")
                }
            }
            if (!isPinEntryKey(event.keyCode)) {
                return true
            }
        }

        // 家长入口键：按下计时 + 到点触发；抬起时再用时间差兜一次底。
        // 有些电视遥控器/ROM 不投递重复事件（只有 down/up），也有 ROM 会把长按当连发，
        // 两条路径任一命中都能进验证页，不依赖 repeatCount。
        if (isPinEntryKey(event.keyCode)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) {
                    longPressFired = false
                    pinKeyDownAt = android.os.SystemClock.uptimeMillis()
                    handler.postDelayed(longPressTask, LONG_PRESS_MS)
                }
            } else if (event.action == KeyEvent.ACTION_UP) {
                handler.removeCallbacks(longPressTask)
                val held = if (pinKeyDownAt > 0L) {
                    android.os.SystemClock.uptimeMillis() - pinKeyDownAt
                } else {
                    0L
                }
                pinKeyDownAt = 0L
                if (!longPressFired && held >= LONG_PRESS_MS) {
                    longPressTask.run()
                }
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return true
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ 计时

    /**
     * 开始累计作答用时。
     *
     * 可重入：重复调用会先把旧的 ticker 撤掉，避免 onResume 反复调用后
     * 出现多个计时器同时往 totalElapsedMs 里加，把用时算成两倍。
     */
    fun startElapsedTicker() {
        stopElapsedTicker()
        val r = object : Runnable {
            override fun run() {
                QuizEngine.accumulateElapsed(1000L)
                handler.postDelayed(this, 1000L)
            }
        }
        elapsedTicker = r
        handler.postDelayed(r, 1000L)
        // 作答计时与血条同步启停：页面在前台才推进
        resumeQuizTimer()
    }

    fun stopElapsedTicker() {
        elapsedTicker?.let { handler.removeCallbacks(it) }
        elapsedTicker = null
        // 页面离开前台 / 收窗：血条一并暂停，免得孩子在后台被白换一道题
        pauseQuizTimer()
        // 讲解层延时回调、长按计时、反馈隐藏也要一并撤掉：
        // 否则页面销毁后 handler 仍持有本 View，既会泄漏，也可能在已收窗后触发一次换题
        handler.removeCallbacks(revealTask)
        handler.removeCallbacks(longPressTask)
        handler.removeCallbacks(hideFeedbackTask)
        // 满圈定格中的换题延时也要撤掉：收窗后不该再换一道题
        handler.removeCallbacks(barTimeoutTask)
    }

    // ------------------------------------------------------------ 血条 / 限时

    /**
     * 按「当前这道题的年级」定本题时限。
     *
     * 取值优先级：
     * 1) 题库里本题自带的 [Question.grade]（1~6）——同一轮里混着不同年级的题时，
     *    高年级题就该短、低年级题就该长，不能拿设置区间一刀切；
     * 2) 取不到（grade 越界 / 0 / 脏数据）时回退到设置区间的下界 [Settings.minGrade]，
     *    再取不到才用中档兜底。
     */
    private fun applyTimeLimitFor(question: Question) {
        val fallback = com.kmika.tvquiz.core.Settings.minGrade.coerceIn(1, 6)
        val grade = question.grade.takeIf { it in 1..6 } ?: fallback
        quizTimeLimitGrade = grade
        quizTimeLimitMs = timeLimitMsForGrade(grade)
        android.util.Log.i(
            "QuizUiTimer",
            "本题年级=$grade（题库grade=${question.grade}） 时限=${quizTimeLimitMs}ms 题号=${question.id}"
        )
    }

    /** 本题实际使用的限时（毫秒），供宿主 / 自检读取 */
    fun currentTimeLimitMs(): Long = quizTimeLimitMs

    /** 本题计时采用的年级（1~6），供宿主 / 自检读取 */
    fun currentTimeLimitGrade(): Int = quizTimeLimitGrade

    /**
     * 换题后重置：记录本题起点，血条归零重走一轮（时长取 [quizTimeLimitMs]）。
     *
     * 只在「真的换了题」时调用（[render]），暂停/恢复一律不走这里：
     * 同题多一次 reset 就会把进度打回 0，看起来就像血条怎么也走不满。
     * 这里无论上一题是哪一档，都会先撤掉旧计时任务（ticker + 满圈定格延时），
     * 保证跨档换题时旧时长不会把新题提前顶掉。
     */
    fun resetQuizTimer() {
        barFired = false
        // 上一题若停在满圈定格里，这条延时会把新题又顶掉一次，必须先撤
        handler.removeCallbacks(barTimeoutTask)
        // 旧 ticker 也必须先停：跨档换题时它的下一帧还会按旧分母推一次进度
        stopBarTicker()
        barStartUptimeMs = android.os.SystemClock.uptimeMillis()
        barFrozenMs = 0L
        barPauseStartMs = 0L
        barMilestone = 0
        timeBar?.setProgress(0f)
        timeBar?.invalidateSelf()
        hintCard.invalidate()
        startBarTicker()
    }

    /**
     * 暂停限时（切后台、讲解层或 PIN 面板打开时）。
     *
     * 不碰进度、只记下暂停起点：暂停期间的时间由 [tickBar] 从总时长里扣掉，
     * 恢复后从原进度接着走，不会因为「没看题」被换掉。
     */
    fun pauseQuizTimer() {
        if (barPauseStartMs == 0L) barPauseStartMs = android.os.SystemClock.uptimeMillis()
        stopBarTicker()
    }

    /**
     * 恢复限时。
     *
     * 已经走满并触发过超时的题不再续跑：那道题的作答窗口已经关闭，
     * 等宿主 render 新题时由 [resetQuizTimer] 重开一轮。
     */
    fun resumeQuizTimer() {
        if (barFired) return
        val now = android.os.SystemClock.uptimeMillis()
        if (barPauseStartMs != 0L) {
            barFrozenMs += (now - barPauseStartMs).coerceAtLeast(0L)
            barPauseStartMs = 0L
        }
        // 已经在跑就不重复挂 ticker，避免一帧被多个 ticker 推进
        if (barTicker == null) startBarTicker()
    }

    private fun startBarTicker() {
        stopBarTicker()
        val r = object : Runnable {
            override fun run() {
                val next = tickBar()
                if (next > 0L) handler.postDelayed(this, next)
            }
        }
        barTicker = r
        handler.postDelayed(r, BAR_TICK_MS)
    }

    private fun stopBarTicker() {
        barTicker?.let { handler.removeCallbacks(it) }
        barTicker = null
    }

    /**
     * 推进一帧血条。
     *
     * 进度 = (now - 本题起点 - 暂停冻结时长) / [quizTimeLimitMs]，纯绝对时间差：
     * 丢帧、晚 tick、被暂停打断都不会让进度永久落后，恢复后立刻回到正确位置。
     * 分母是「本题年级对应的时限」，换题时由 [applyTimeLimitFor] 刷新。
     *
     * @return 下次刷新间隔（毫秒）；0 表示本题已走满、计时器应停下。
     *         暂停态（后台 / 讲解层 / PIN 面板）把间隔拉长到 200ms，只留一个轻量探针。
     */
    private fun tickBar(): Long {
        val now = android.os.SystemClock.uptimeMillis()
        val running = canRunQuizTimer()
        if (!running) {
            if (barPauseStartMs == 0L) barPauseStartMs = now
        } else if (barPauseStartMs != 0L) {
            barFrozenMs += (now - barPauseStartMs).coerceAtLeast(0L)
            barPauseStartMs = 0L
        }
        if (barStartUptimeMs == 0L) barStartUptimeMs = now
        val frozenNow = if (barPauseStartMs != 0L) (now - barPauseStartMs).coerceAtLeast(0L) else 0L
        val elapsed = (now - barStartUptimeMs - barFrozenMs - frozenNow).coerceAtLeast(0L)
        val progress = (elapsed.toFloat() / quizTimeLimitMs).coerceIn(0f, 1f)
        // 每 tick 无条件推进度：不做「值没变就跳过」的优化，
        // 卡片被系统重建 / 重绘后也能在下一帧立刻回到正确进度。
        timeBar?.setProgress(progress)
        // 每 25% 打一条自检日志：四段耗时应当约等于 总时长/4，用来确认匀速走满整圈
        val milestone = (progress * 4f).toInt().coerceIn(0, 4)
        if (milestone > barMilestone) {
            barMilestone = milestone
            android.util.Log.i(
                "QuizUiTimer",
                "进度 ${milestone * 25}% 用时=${elapsed}ms 总时长=${quizTimeLimitMs}ms 年级=$quizTimeLimitGrade"
            )
        }
        // 背景 Drawable 的 invalidateSelf 在部分 TV ROM 上不会把宿主 View 标脏，
        // 表现为边框只画了开头一小段之后就不再更新，这里强制卡片重绘兜底。
        hintCard.invalidate()
        if (elapsed < quizTimeLimitMs) return if (running) BAR_TICK_MS else 200L
        if (barFired) return 0L
        barFired = true
        // 最后一帧必须显式顶到 1f：末帧可能只到 0.997，
        // 不补齐就会看到「差一小截就消失」。
        timeBar?.setProgress(1f)
        hintCard.invalidate()
        // 满圈先定格 BAR_FULL_HOLD_MS 让闭合边框被看清，再换题；
        // 用可撤销的 barTimeoutTask，收窗 / 重置 / 摘窗时统一 removeCallbacks。
        handler.removeCallbacks(barTimeoutTask)
        handler.postDelayed(barTimeoutTask, BAR_FULL_HOLD_MS)
        return 0L
    }

    /**
     * 限时是否该走。
     *
     * 三种情况一律暂停：页面不可见（切后台 / 收窗中）、讲解层打开、家长 PIN 面板打开。
     * 否则孩子根本没看到题，或者正在读解析，血条却走满把题换掉了。
     */
    private fun canRunQuizTimer(): Boolean {
        if (!isAttachedToWindow || windowVisibility != View.VISIBLE) return false
        if (revealOpen) return false
        if (::pinPad.isInitialized && pinPad.visibility == View.VISIBLE) return false
        return true
    }

    /**
     * 限时边框（时长按本题年级分档：60s / 45s / 30s）。
     *
     * 挂在右侧「温馨小提示」卡片的 background 上（与无描边底图组成 LayerDrawable），
     * 沿卡片圆角外框走一圈：起点在**顶边左端**，**顺时针**（顶边 → 右边 → 底边 → 左边），
     * 走满一整圈（本题时限）即超时换题。
     *
     * 实现要点：
     * - 路径按「内缩半个线宽」构建，描边外沿正好压住卡片外框，不会超出 bounds 被父布局裁掉；
     * - 进度用 [android.graphics.PathMeasure.getSegment] 截取 0..progress*len 的子段，
     *   两端是干净的平头，不会在圆角转弯处露出接缝；
     * - 进度为 0 时只画整圈 [trackColor] 轨道，卡片看起来仍是改造前那条描边；
     * - 线宽固定 [strokePx]，不随卡片尺寸变化，也不挡文字（背景在子 View 之下绘制）。
     */
    private class TimeBarBackground(
        private val strokePx: Float,
        /** 卡片圆角半径：与底图 corners 一致，路径半径按内缩量同步扣减 */
        private val cornerRadiusPx: Float,
        /** 轨道色（原卡片边框色 accent_dim） */
        private val trackColor: Int,
        /** 进度色（强调色 accent） */
        private val progressColor: Int
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val rect = RectF()
        private val path = android.graphics.Path()
        private val measure = android.graphics.PathMeasure()
        private var pathLength = 0f
        private var progress = 0f

        /**
         * 设置进度。每帧无条件执行：不比对旧值直接置位并 invalidateSelf，
         * 避免「本帧数值恰巧相同」时被跳过，导致宿主重建后停在旧画面。
         */
        fun setProgress(value: Float) {
            progress = value.coerceIn(0f, 1f)
            invalidateSelf()
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            rebuildPath()
        }

        private fun rebuildPath() {
            val b = bounds
            path.reset()
            pathLength = 0f
            if (b.isEmpty) return
            val inset = strokePx / 2f
            val r = (cornerRadiusPx - inset).coerceAtLeast(0f)
            rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
            if (r <= 0f) {
                path.addRect(rect, android.graphics.Path.Direction.CW)
            } else {
                // 手工拼一条从「顶边左端」出发、顺时针绕一圈的路径：
                // addRoundRect 的起始点依赖平台实现，这里显式定死起点与方向，
                // 保证进度一定从顶边左端起步，沿 顶边 → 右边 → 底边 → 左边 推进。
                val oval = RectF()
                path.moveTo(rect.left + r, rect.top)
                path.lineTo(rect.right - r, rect.top)
                oval.set(rect.right - 2 * r, rect.top, rect.right, rect.top + 2 * r)
                path.arcTo(oval, 270f, 90f, false)
                path.lineTo(rect.right, rect.bottom - r)
                oval.set(rect.right - 2 * r, rect.bottom - 2 * r, rect.right, rect.bottom)
                path.arcTo(oval, 0f, 90f, false)
                path.lineTo(rect.left + r, rect.bottom)
                oval.set(rect.left, rect.bottom - 2 * r, rect.left + 2 * r, rect.bottom)
                path.arcTo(oval, 90f, 90f, false)
                path.lineTo(rect.left, rect.top + r)
                oval.set(rect.left, rect.top, rect.left + 2 * r, rect.top + 2 * r)
                path.arcTo(oval, 180f, 90f, false)
            }
            // 显式闭合：路径末点本就落在起点（顶边左端），close() 让轮廓成为
            // 真正的闭合曲线，PathMeasure 的长度与首尾接缝都不会差一点点。
            path.close()
            measure.setPath(path, false)
            pathLength = measure.length
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty || pathLength <= 0f) return
            // 轨道：整圈画满，进度为 0 时等价于原来的卡片描边
            paint.color = trackColor
            canvas.drawPath(path, paint)
            if (progress <= 0f) return
            if (progress >= 1f) {
                // 满圈时直接画整条闭合路径：不走 getSegment 的边界，
                // 闭合处一定是严丝合缝的一整圈，不会留 1px 缺口。
                paint.color = progressColor
                canvas.drawPath(path, paint)
                return
            }
            // 每帧新建 Path：部分 TV ROM 会按 Path 实例缓存硬件几何，
            // 复用同一个 Path 只 reset+getSegment 时缓存不刷新，
            // 画面就停在最初那一小段不再往后走。
            val seg = android.graphics.Path()
            if (measure.getSegment(0f, pathLength * progress, seg, true)) {
                paint.color = progressColor
                canvas.drawPath(seg, paint)
            }
        }

        override fun setAlpha(alpha: Int) {
            // 颜色本身自带透明度，不让外部再叠加一层
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            // 固定配色，忽略外部滤镜
        }

        @Deprecated("Deprecated in API 29", ReplaceWith(""))
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** 简易流式布局：子 View 横向排列，一行放不下自动换行（知识点胶囊用） */
    private class FlowLayout(context: Context) : ViewGroup(context) {

        private var hGap = 0
        private var vGap = 0

        fun setHGap(v: Int) { hGap = v }
        fun setVGap(v: Int) { vGap = v }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = MeasureSpec.getSize(widthMeasureSpec)
            val childWSpec = MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST)
            val childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            var x = 0
            var lineH = 0
            var totalH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == GONE) continue
                measureChild(c, childWSpec, childHSpec)
                val cw = c.measuredWidth
                val ch = c.measuredHeight
                if (x > 0 && x + hGap + cw > maxW) {
                    totalH += lineH + vGap
                    x = cw
                    lineH = ch
                } else {
                    x += (if (x == 0) 0 else hGap) + cw
                    lineH = Math.max(lineH, ch)
                }
            }
            totalH += lineH
            setMeasuredDimension(
                resolveSize(maxW, widthMeasureSpec),
                resolveSize(totalH, heightMeasureSpec)
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxW = r - l
            var x = 0
            var y = 0
            var lineH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == GONE) continue
                val cw = c.measuredWidth
                val ch = c.measuredHeight
                if (x > 0 && x + hGap + cw > maxW) {
                    x = 0
                    y += lineH + vGap
                    lineH = 0
                }
                c.layout(x, y, x + cw, y + ch)
                x += cw + hGap
                lineH = Math.max(lineH, ch)
            }
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    /** 字号自适应：可用空间不够就自动缩字，保证内容始终留在一屏内 */
    private fun TextView.autoSize(minSp: Int, maxSp: Int) {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, maxSp.toFloat())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setAutoSizeTextTypeUniformWithConfiguration(
                minSp, maxSp, 1, TypedValue.COMPLEX_UNIT_SP
            )
        }
    }

    private fun lpMatchWrap(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
}
