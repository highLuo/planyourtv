package com.kmika.tvquiz

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import com.kmika.tvquiz.core.ExternalUi
import com.kmika.tvquiz.core.KioskLock
import com.kmika.tvquiz.core.Settings
import com.kmika.tvquiz.data.QuizEngine
import com.kmika.tvquiz.ui.QuizUi

/**
 * 答题页宿主基类：把 QuizUi 的接线、选题渲染、判题、家长 PIN、右下角设置入口统一收在这里。
 *
 * 两条链路都复用它，行为完全一致：
 * - [QuizActivity]：悬浮窗被 ROM 拦截时的兜底全屏弹题页，答对即收；
 * - [MainActivity]：应用启动页（做题页），答对后继续出下一题。
 */
abstract class QuizPageActivity : Activity() {

    companion object {
        /** 「题库加载中」占位提示的停留时长；题库就绪后会被真正的题目覆盖 */
        private const val BANK_WAIT_HINT_MS = 60_000L

        /** 两次回拉的最小间隔：防止「拉起 → onStop → 再拉起」把屏幕闪成花屏 */
        private const val PULL_BACK_GAP_MS = 1_500L
        /** 连续回拉的统计窗口 */
        private const val PULL_BACK_BURST_WINDOW_MS = 20_000L
        /** 窗口内最多回拉几次；超出即放弃，交给守护服务兜底 */
        private const val PULL_BACK_MAX_TIMES = 6
        /** 距上次回拉超过这个时长，才认为「真的稳定回到前台」，可以复位计数 */
        private const val PULL_BACK_STABLE_MS = 3_000L
        /** 全屏沉浸设置的最小重入间隔 */
        private const val HIDE_UI_GAP_MS = 1_000L
    }

    protected var ui: QuizUi? = null

    /**
     * 本轮是否已经结束（答对 / 家长解锁 / 状态损坏）。
     *
     * 结束到真正收窗之间有 700ms 的反馈停留窗口，期间若 Activity 再来一次
     * onResume（焦点变化、系统弹层等），refresh() 会因为 pending 已为 false
     * 而重新 triggerSession 抽下一题，表现就是「答对了却继续出题、窗口不关」。
     * 因此这里记住「本轮已结束」，此后一律不再出题。
     */
    protected var roundClosed: Boolean = false
        private set

    /** 主线程 Handler：HOME 逃逸后延时把自己拉回前台 */
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * HOME 逃逸回拉任务。
     *
     * 普通应用无法消费 HOME 键（只有桌面 / 设备所有者能真正拦掉），
     * 这里用「一离开就立刻把自己顶回前台」实现等效效果：
     * 孩子按 HOME 时桌面最多闪一下，随即又被答题页盖住。
     */
    private val pullBackRunnable = Runnable {
        if (isFinishing) return@Runnable
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed) return@Runnable
        // 答完 / 家长在设置页 / 已无待答题：一律不拉回
        if (roundClosed || answeredCorrect) return@Runnable
        if (!QuizEngine.isPending()) return@Runnable
        if (SettingsActivity.isOpen) return@Runnable
        if (pullBackGaveUp) return@Runnable

        val now = android.os.SystemClock.elapsedRealtime()
        // 应用内做题页（MainActivity）正在前台时，绝不能再把自己顶回去：
        // 孩子/家长从桌面点开应用就是在做题页上答题，此时把弹题窗 reorder 上来
        // 会形成「做题页 → 弹题窗 → 再做题页」的空转，屏幕来回闪。
        if (this !is MainActivity && MainActivity.isForeground) return@Runnable
        // 冷却：两次回拉至少隔 1.5 秒，避免拉起瞬间又收到 onStop 造成高频闪烁
        if (now - lastPullBackAt < PULL_BACK_GAP_MS) return@Runnable
        // 次数上限：20 秒内连续 6 次还拉不回来，说明这台机器的 ROM 就是不给回拉，
        // 继续硬拉只会闪屏，索性停手，由守护服务 3 秒一次的兜底 tick 接管
        if (now - pullBackBurstStartAt > PULL_BACK_BURST_WINDOW_MS) {
            pullBackBurstStartAt = now
            pullBackBurst = 0
        }
        if (pullBackBurst >= PULL_BACK_MAX_TIMES) {
            pullBackGaveUp = true
            Log.w(pageTag, "连续回拉 $pullBackBurst 次仍未回到前台，本次停留不再回拉，交给守护兜底")
            return@Runnable
        }
        lastPullBackAt = now
        pullBackBurst++
        try {
            startActivity(
                Intent(this, this.javaClass).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                }
            )
            Log.i(pageTag, "检测到 HOME/切换应用离开答题页，已拉回（第 $pullBackBurst 次）")
        } catch (t: Throwable) {
            Log.e(pageTag, "拉回答题页失败", t)
        }
    }

    /** 已答对、正在展示反馈：这 3 秒停留期内不再接受任何作答 */
    private var answeredCorrect: Boolean = false

    /**
     * 回拉节流：部分电视 ROM 会「拉起 → 立刻 onStop → 再拉起」地循环，
     * 250ms 一次的无脑回拉会把屏幕闪成花屏。这里加冷却窗口与次数上限，
     * 超出后本次停留不再回拉，交给守护服务每 3 秒的兜底 tick 处理。
     */
    private var lastPullBackAt = 0L
    private var pullBackBurst = 0
    private var pullBackBurstStartAt = 0L
    private var pullBackGaveUp = false

    /** 日志 TAG */
    protected abstract val pageTag: String

    /**
     * 是否启用「HOME 逃逸自我拉回」。
     *
     * 只有守护弹题通道 [QuizActivity] 需要打开；应用内做题页关掉，
     * 因为它和守护服务会同时抢前台（一个拉自己、一个拉 QuizActivity），表现就是闪屏。
     */
    protected open val supportsPullBack: Boolean = false

    /** 本轮结束（答对 / 家长 PIN 解锁 / 状态损坏）后的动作 */
    protected abstract fun onRoundFinished()

    /**
     * 保证当前有一道题可作答。
     *
     * @return false 表示这一页现在不该显示题目，宿主应自行收尾
     */
    protected open fun ensureRound(): Boolean = QuizEngine.isPending()

    /**
     * 守护已被家长关闭时，这一页该怎么表现。
     *
     * 默认：不留界面，直接收窗（弹题通道 [QuizActivity] 走这条）。
     * 应用启动页 [MainActivity] 重写它，改成展示「守护已关闭」静态页；
     * 否则家长从桌面点开应用只会闪一下就退回电视，看起来像应用坏了。
     */
    protected open fun onGuardDisabled() {
        QuizEngine.clearPendingForDisabled()
        onRoundFinished()
    }

    /** 整页按屏幕宽度等比缩放：字号与间距同步放大/缩小，避免挤压 */
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.kmika.tvquiz.core.UiScale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val view = QuizUi(this)
        view.onSelect = { index -> handleSelect(index) }
        // 血条按本题年级时限走满仍未作答：换下一题
        view.onTimeout = { handleTimeout() }
        view.onLongPressPin = { view.showPinPad() }
        view.onLongPressPinVerified = {
            handleParentUnlock()
            // 1.0.18：图标不再隐藏，长按 MENU 仍保留为答题页内直达家长设置的快捷通道
            openSettings()
        }
        view.onSettingsClick = { openSettings() }
        // 学霸模式下的「退出学霸模式」：PIN 验完回这里，关掉学霸模式恢复常规守护
        view.onExitStudy = { exitStudyMode() }
        setContentView(view)
        ui = view
    }

    /** 按引擎当前状态渲染一题 */
    protected fun refresh() {
        val view = ui ?: return
        // 本轮已结束：绝不再抽新题，等宿主收窗
        if (roundClosed) return
        // 刚答对、正在展示「答对啦」的停留期：不要再重渲染/提前收窗，
        // 否则系统弹层带来的一次 onResume 就会把 3 秒反馈吃掉
        if (answeredCorrect) return
        // 答错讲解正在展示：render() 会先关掉讲解层，导致「按 HOME 再回来讲解消失、
        // 题目还停在原处」，孩子会以为没答过而重复作答。讲解期间一律不重绘。
        if (view.isRevealing()) return
        // 守护被家长关掉：遗留 pending 不再作数，去留交给宿主决定。
        // 否则「关掉守护 → 从桌面点开应用」会被 LockTask 锁住要求答题，家长自己也退不出去。
        if (!Settings.enabled) {
            onGuardDisabled()
            return
        }
        if (!ensureRound()) {
            // 冷启动竞态：题库还在后台解析（18000 题约 2 秒），这时必须「等待」而不是收窗，
            // 否则点开应用只会闪一下就退回桌面——用户看到的就是「什么也没有」。
            if (com.kmika.tvquiz.data.QuestionBank.isLoading()) {
                Log.i(pageTag, "题库加载中，先占位等待就绪后再出题")
                view.showFeedback("题库加载中，请稍候…", BANK_WAIT_HINT_MS)
                waitBankThenRefresh()
                return
            }
            onRoundFinished()
            return
        }
        val q = QuizEngine.currentQuestion()
        if (q == null) {
            // 残留 pending + 题库还没解析完：byId() 此时查不到题，若直接收窗，
            // 冷启动点开应用就会闪退回桌面，所以同样必须先等待题库。
            if (com.kmika.tvquiz.data.QuestionBank.isLoading()) {
                Log.i(pageTag, "题库加载中（当前题尚未入索引），等待就绪后再出题")
                view.showFeedback("题库加载中，请稍候…", BANK_WAIT_HINT_MS)
                waitBankThenRefresh()
                return
            }
            onRoundFinished()
            return
        }
        view.render(q, QuizEngine.currentOrder(), QuizEngine.currentWrongCount(), flashWrong = false)
    }

    /** 是否已注册题库就绪回调（避免重复注册） */
    private var waitingBank = false

    /** 题库就绪后自动重试出题；页面已关闭则不再回调 */
    private fun waitBankThenRefresh() {
        if (waitingBank) return
        waitingBank = true
        com.kmika.tvquiz.data.QuestionBank.whenReady {
            waitingBank = false
            if (roundClosed || isFinishing) return@whenReady
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed) return@whenReady
            refresh()
        }
    }

    /**
     * 讲解层用 OK 关闭后，同一次按键的 UP 会落到刚获焦的选项上，
     * 由 DecorView 直接派发给它，绕过 [QuizUi.dispatchKeyEvent]。
     * 这一层是唯一能可靠拦到的地方，拦不住就会出现「讲解一关就又答一次原题」。
     */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (ui?.consumeConfirmUpIfPending(event) == true) return true
        // 家长隐藏入口②：上键短按 5 次。必须在 Activity 层统计——焦点落在选项 View 上时
        // 方向键会被子 View 直接消费，QuizUi.dispatchKeyEvent 收不到，入口会失效。
        if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP &&
            event.action == android.view.KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            !roundClosed && !isFinishing
        ) {
            ui?.noteUpTapFromHost()
        }
        return super.dispatchKeyEvent(event)
    }

    /** 收掉本轮：只允许触发一次，避免重复 finish / 重复回调 */
    private fun closeRound() {
        if (roundClosed) return
        roundClosed = true
        Log.i(pageTag, "closeRound：收窗")
        // LockTask 状态下系统会拒绝 finish 任务根（日志「Not finishing task in lock task mode」），
        // 必须先 stopLockTask 再收窗，否则答对后窗口关不掉、孩子被卡在答题页。
        KioskLock.exit(this)
        // 弹窗链路（悬浮窗 / QuizActivity）收窗时，把底下还活着的做题页壳一起关掉，
        // 否则它会在后台留一个可被「最近应用」唤回、还能继续答题的界面。
        if (this !is MainActivity) MainActivity.closeIfAlive()
        onRoundFinished()
    }

    private fun handleSelect(index: Int) {
        val view = ui ?: return
        if (roundClosed || answeredCorrect) return
        when (val r = QuizEngine.answer(index)) {
            is QuizEngine.Result.Correct -> {
                if (Settings.studyMode) {
                    // 学霸模式：答对不关窗，短暂反馈后立刻换下一题
                    answeredCorrect = true
                    // 判题即落盘，界面同步刷新，不让统计慢半拍
                    view.refreshStats()
                    view.showFeedback("答对啦！下一题…", 900L)
                    view.postDelayed({
                        answeredCorrect = false
                        if (roundClosed || isFinishing) return@postDelayed
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed) {
                            return@postDelayed
                        }
                        if (QuizEngine.nextInStudyMode()) {
                            refresh()
                        } else {
                            view.showFeedback("题库暂时用完了，请家长更新题库", 4_000L)
                        }
                    }, 900L)
                    return
                }
                // 答对后先停 3 秒把「答对啦」反馈留给孩子看清，再收窗退出
                answeredCorrect = true
                // 判题即落盘，界面同步刷新，不让统计慢半拍
                view.refreshStats()
                view.showFeedback("答对啦！", QuizUi.CORRECT_HOLD_MS + 300L)
                // 兜底：即使宿主忘记收窗，也必须关掉，绝不继续出下一题
                view.postDelayed({
                    // 页面若已被系统回收/收窗，绝不能再触发一次全校验收尾，
                    // 否则会把家长刚打开的主界面或设置页一起关掉
                    Log.i(pageTag, "答对收窗计时到：isFinishing=$isFinishing answered=$answeredCorrect")
                    if (isFinishing) return@postDelayed
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed) {
                        return@postDelayed
                    }
                    closeRound()
                }, QuizUi.CORRECT_HOLD_MS)
            }

            is QuizEngine.Result.Wrong -> showWrongExplanation(r)

            is QuizEngine.Result.Next -> {
                view.render(r.question, r.order, r.wrongCount, flashWrong = true)
                // 换题后补一次上锁：答错讲解 / 换题会短暂丢锁，不补就出现「换题后按 HOME 能回桌面」
                relockIfNeeded()
            }

            is QuizEngine.Result.Exhausted ->
                view.showFeedback("题库暂时用完了，请家长检查题库")

            is QuizEngine.Result.Broken -> {
                QuizEngine.unlockByParent()
                closeRound()
            }
        }
    }

    /**
     * 血条走满（本题年级对应时限：1~2 年级 60s、3 年级 45s、4~6 年级 30s）仍未作答：自动换下一题。
     *
     * 语义等同「长时间无操作换题」：不记错题、不计答错次数，本轮 pending 不变，
     * 唯一出口仍是答对或家长 PIN。换题后 [QuizUi.render] 会把血条归零重走一轮。
     */
    private fun handleTimeout() {
        val view = ui ?: return
        // 已答对（3 秒反馈期）/ 本轮已收窗 / 讲解层正在展示：一律不换题
        if (roundClosed || answeredCorrect || view.isRevealing()) return
        val next = QuizEngine.replaceByTimeout()
        if (next == null) {
            // 题库抽空：保留当前画面，只提示家长，不把孩子丢在空白页
            view.showFeedback("题库暂时用完了，请家长检查题库", 4_000L)
            return
        }
        Log.i(pageTag, "血条走满 ${view.currentTimeLimitMs()}ms（${view.currentTimeLimitGrade()} 年级）未作答，已自动换下一题")
        view.render(next.question, next.order, next.wrongCount, flashWrong = false)
        relockIfNeeded()
    }

    /**
     * 答错：先把「错在哪 + 正确答案 + 解析」讲清楚，讲完再换下一题。
     * 换题动作放在讲解结束回调里，避免孩子还没看清就跳走。
     */
    protected fun showWrongExplanation(wrong: QuizEngine.Result.Wrong) {
        val view = ui ?: return
        // 答错已落盘，先把底部「答对 X · 答错 Y」刷上去，孩子在解析期间就能看到
        view.refreshStats()
        val order = QuizEngine.currentOrder()
        view.revealWrong(
            question = wrong.question,
            order = order,
            chosenDisplayIndex = wrong.chosenDisplayIndex,
            correctDisplayIndex = wrong.correctDisplayIndex
        ) {
            // 讲解期间页面可能已经被家长 PIN 解锁 / 系统回收：
            // 这时绝不能再 moveToNext()，否则题目被白白消耗，孩子下次回来还是这道
            if (roundClosed || isFinishing) return@revealWrong
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed) {
                return@revealWrong
            }
            val next = QuizEngine.moveToNext()
            val v = ui
            if (v == null) return@revealWrong
            if (next == null) {
                v.showFeedback("题库暂时用完了，请家长检查题库")
            } else {
                v.render(next.question, next.order, next.wrongCount, flashWrong = false)
                relockIfNeeded()
            }
        }
    }

    /**
     * 退出学霸模式（答题页右下角按钮，PIN 校验通过后进入）。
     *
     * 关掉学霸开关 -> 清掉当前待答题 -> 收窗；守护服务仍在跑，随即回到常规间隔弹题。
     */
    protected fun exitStudyMode() {
        Settings.studyMode = false
        Log.i(pageTag, "家长退出学霸模式，恢复常规守护")
        QuizEngine.unlockByParent()
        closeRound()
    }

    private fun handleParentUnlock() {
        QuizEngine.unlockByParent()
        closeRound()
    }

    /** 右下角齿轮：进入家长设置页（PIN 校验在设置页内部完成） */
    protected fun openSettings() {
        // 先置位，堵住 startActivity 到 onCreate 之间守护 tick 弹窗的空窗期
        SettingsActivity.markLaunching()
        try {
            startActivity(
                Intent(this, SettingsActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                }
            )
        } catch (t: Throwable) {
            SettingsActivity.clearLaunching()
            Log.e(pageTag, "打开家长设置失败", t)
        }
        // 拉起被静默拦截时复位标记，避免 isOpen 永久为 true 把弹题冻死。
        // 走 uiHandler 并在 onDestroy 里撤掉，别让这个延时任务一直攥着页面实例
        uiHandler.removeCallbacks(settingsLaunchCheck)
        uiHandler.postDelayed(settingsLaunchCheck, 1500L)
    }

    private val settingsLaunchCheck = Runnable {
        if (SettingsActivity.isOpen && !SettingsActivity.isLive) {
            SettingsActivity.clearLaunching()
            Log.w(pageTag, "家长设置页未真正拉起，已复位 launching 标记")
        }
    }

    override fun onResume() {
        super.onResume()
        // 已经回到答题页说明家长的外部操作结束，恢复正常守护/上锁，不用等豁免自然过期
        ExternalUi.release()
        hideSystemUi()
        // 真正稳定停留过之后才复位回拉计数。
        // 注意不能无条件复位：被自己拉回来的那次 onResume 距上次回拉只有几十毫秒，
        // 若在这里清零，ROM 的「拉起→onStop→再拉起」循环就永远触发不到上限。
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (lastPullBackAt == 0L || nowMs - lastPullBackAt > PULL_BACK_STABLE_MS) {
            pullBackGaveUp = false
            pullBackBurst = 0
            pullBackBurstStartAt = 0L
        }
        // 本轮已结束（已答对）：回到前台就直接收窗，绝不重新出题
        if (roundClosed) {
            Log.i(pageTag, "本轮已结束，收窗")
            // 锁态下任务根不允许被 finish，先解锁再收
            KioskLock.exit(this)
            finish()
            return
        }
        // 回到前台重新开始计作答用时（onPause 已经停掉，重复调用内部会去重）
        ui?.startElapsedTicker()
        refresh()
        // 设备所有者场景：由系统层禁用 HOME（Lock Task）。
        // 非 device owner / 总开关关闭时 enter() 直接返回 false，回拉链路行为完全不变。
        // 只在「真有未答完的题」时上锁：空闲等题时保持可切走，避免锁任务影响守护服务弹题。
        // 若此刻窗口还没拿到焦点，enter() 会返回 false，由下面的 onWindowFocusChanged 补上。
        if (!roundClosed && !isFinishing && QuizEngine.isPending()) KioskLock.enter(this)
    }

    /**
     * 上锁时机的关键约束：必须等窗口真正拿到焦点再 startLockTask。
     *
     * 1.0.24 真机事故：在 onResume 里立即上锁，部分 ROM 会在锁定时让窗口失去焦点，
     * DPAD 事件被 systemui 接走，表现为答题页按 OK 完全无反应。
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !roundClosed && !isFinishing && QuizEngine.isPending()) {
            KioskLock.enter(this)
        }
    }

    /**
     * 换题后补锁。
     *
     * Lock Task 在答错讲解/换题的过程中会短暂释放（部分 ROM 上还会直接掉锁），
     * 若不补，孩子换题后按 HOME 就能回桌面。这里在每次 render 新题后重试一次。
     */
    private fun relockIfNeeded() {
        if (roundClosed || answeredCorrect) return
        if (!QuizEngine.isPending()) return
        KioskLock.enter(this)
    }

    override fun onPause() {
        // 页面不在前台就别再累计作答用时了，
        // 否则被 HOME 压在后台的答题页会一直往 totalElapsedMs 里加，成绩严重失真
        ui?.stopElapsedTicker()
        super.onPause()
        // 离开答题会话（答对收窗、家长进设置页、切应用）立刻解锁，保证不锁死；
        // 非 device owner 时内部判定为未上锁，直接返回
        KioskLock.exit(this)
    }

    /** HOME 键 / 切换到其他应用时系统会回调这里：答题未完成就立刻拉回 */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        schedulePullBack()
    }

    /** 部分 ROM 对 HOME 只走 onStop：再补一道 */
    override fun onStop() {
        super.onStop()
        if (!isFinishing) schedulePullBack()
    }

    private fun schedulePullBack() {
        // 只有弹题通道（QuizActivity）才自我拉回。
        // 应用内做题页（MainActivity）不拉：否则孩子按 HOME 时它会自己弹回来，
        // 同时守护服务也在弹 QuizActivity，两个窗口互相抢占前台，屏幕就会来回闪。
        if (!supportsPullBack) return
        if (roundClosed || answeredCorrect) return
        if (!QuizEngine.isPending()) return
        if (SettingsActivity.isOpen) return
        // 家长主动进系统设置 / 安装器 / 浏览器：别把他从系统界面拉回来
        if (ExternalUi.isHeld()) return
        uiHandler.removeCallbacks(pullBackRunnable)
        // 稍等一拍再拉：等系统把桌面切换走完，否则会被这次切换覆盖掉
        uiHandler.postDelayed(pullBackRunnable, 250L)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(pullBackRunnable)
        uiHandler.removeCallbacks(settingsLaunchCheck)
        ui?.stopElapsedTicker()
        ui = null
        // 兜底解锁：正常路径 onPause 已经解过，这里只处理「没走 onPause 直接销毁」的极端情况
        KioskLock.exit(this)
        super.onDestroy()
    }

    /** 返回键不允许退出，家长出口只留长按 PIN */
    @Deprecated("Deprecated in API 33", ReplaceWith(""))
    override fun onBackPressed() {
        // 刻意留空：拦截返回键
    }

    /** 上次执行全屏沉浸设置的时刻：部分 ROM 每次 hide 系统栏都会重排一帧，连着调就是闪屏 */
    private var lastHideUiAt = 0L

    /** 全屏锁定：隐藏系统栏、内容按整屏绘制 */
    protected fun hideSystemUi() {
        // 1 秒内重复调用没有意义（系统栏状态没变），直接跳过，避免 ROM 反复重排导致闪屏
        val nowUi = android.os.SystemClock.elapsedRealtime()
        if (lastHideUiAt != 0L && nowUi - lastHideUiAt < HIDE_UI_GAP_MS) return
        lastHideUiAt = nowUi
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            (android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)

        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { c ->
                c.hide(android.view.WindowInsets.Type.systemBars())
                c.systemBarsBehavior =
                    android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }
}
