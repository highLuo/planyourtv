package com.kmika.tvquiz.data

import android.util.Log
import com.kmika.tvquiz.core.BootInfo
import com.kmika.tvquiz.core.RuntimeState
import com.kmika.tvquiz.core.Settings
import com.kmika.tvquiz.core.StateStore
import java.util.UUID

/**
 * 答题引擎。Overlay 与 QuizActivity 都只调用这里，
 * 保证「悬浮窗」和「兜底 Activity」两条链路行为完全一致。
 *
 * 铁律：任何会改变 pending 的操作，都必须先落盘，再更新 UI。
 */
object QuizEngine {

    private const val TAG = "QuizEngine"

    sealed class Result {
        /** 答对，本轮结束 */
        data class Correct(val question: Question) : Result()

        /** 换到下一题（由 [moveToNext] 返回） */
        data class Next(val question: Question, val order: List<Int>, val wrongCount: Int) : Result()

        /**
         * 答错：先把正确答案与解析揭示给孩子看，题目本身**不立即替换**。
         * UI 展示完毕后调用 [moveToNext] 才真正换题，避免孩子还没看清就跳走。
         */
        data class Wrong(
            val question: Question,
            val chosenDisplayIndex: Int,
            val correctDisplayIndex: Int,
            val wrongCount: Int
        ) : Result()

        /** 题库被抽干（正常不会发生） */
        object Exhausted : Result()

        /** 当前没有有效题目（状态损坏） */
        object Broken : Result()
    }

    fun currentQuestion(): Question? {
        val s = StateStore.load()
        if (!s.pending) return null
        return QuestionBank.byId(s.currentQuestionId)
    }

    fun currentOrder(): List<Int> = StateStore.load().optionOrder

    fun currentWrongCount(): Int = StateStore.load().wrongCount

    fun isPending(): Boolean = StateStore.load().pending

    /**
     * 开一轮新弹窗：选题 -> 冻结 -> 落盘。
     * @return 落盘成功才返回 true，调用方此时才可以显示窗口。
     */
    fun triggerSession(): Boolean {
        val state = StateStore.load()

        // 已有一轮在进行中，直接复用，不重新抽题（重启后原题重现的关键）
        if (state.pending && state.currentQuestionId.isNotBlank()) {
            return true
        }

        // 题库改成后台加载后，开机头一两秒内可能还没就绪：
        // 这时绝不能当作「题库为空」处理（会重置计时、误报无题），直接跳过本次。
        if (!QuestionBank.isReady()) {
            Log.i(TAG, "题库尚未就绪，跳过本次出题")
            return false
        }

        val question = QuestionPicker.pickNext(state)
        if (question == null) {
            Log.w(TAG, "题库为空，跳过本次弹窗")
            return false
        }

        val now = System.currentTimeMillis()
        state.pending = true
        state.sessionId = UUID.randomUUID().toString()
        state.pendingSince = now
        state.triggerBootCount = BootInfo.count()
        state.currentQuestionId = question.id
        state.optionOrder = QuestionPicker.randomOrder()
        state.wrongCount = 0
        state.totalElapsedMs = 0L
        rememberAsked(state, question.id)
        state.lastSubject = question.subject
        if (now > state.lastMaxWallClock) state.lastMaxWallClock = now

        Settings.recordPopup()
        return StateStore.save(state)
    }

    /**
     * 学霸模式专用：答对后不关窗，直接换下一题，保持 pending 连续。
     *
     * 与 [triggerSession] 的区别是：这里一去重池（askedIds）不清空，
     * 连续答题时不会刚出过的题马上又出现；只有该范围刷完才会由 QuestionPicker 自己翻轮。
     */
    fun nextInStudyMode(): Boolean {
        if (!QuestionBank.isReady()) {
            Log.i(TAG, "题库尚未就绪，学霸模式暂不出题")
            return false
        }
        val state = StateStore.load()
        val question = QuestionPicker.pickNext(state)
        if (question == null) {
            Log.w(TAG, "题库为空，学霸模式无法继续出题")
            return false
        }

        val now = System.currentTimeMillis()
        state.pending = true
        state.sessionId = UUID.randomUUID().toString()
        state.pendingSince = now
        state.triggerBootCount = BootInfo.count()
        state.currentQuestionId = question.id
        state.optionOrder = QuestionPicker.randomOrder()
        state.wrongCount = 0
        state.totalElapsedMs = 0L
        rememberAsked(state, question.id)
        state.lastSubject = question.subject
        if (now > state.lastMaxWallClock) state.lastMaxWallClock = now

        Settings.recordPopup()
        return StateStore.save(state)
    }

    /** 记录本轮已出过的题，最多保留 500 条，避免状态文件无限膨胀 */
    private fun rememberAsked(state: RuntimeState, id: String) {
        if (state.askedIds.contains(id)) return
        state.askedIds.add(id)
        while (state.askedIds.size > 500) state.askedIds.removeAt(0)
    }

    /**
     * 家长切换年级后调用：把当前进行中的题换成新年级的题。
     *
     * pending 状态与观看计时保持不变，家长退出设置页立刻看到新年级题目，
     * 不会出现「改了年级却还显示旧年级题」的情况。
     */
    fun reseedByGrade(): Boolean {
        val state = StateStore.load()
        if (!state.pending) return false
        state.askedIds.clear()
        val question = QuestionPicker.pickNext(state) ?: return false
        state.currentQuestionId = question.id
        state.optionOrder = QuestionPicker.randomOrder()
        state.wrongCount = 0
        state.totalElapsedMs = 0L
        state.askedIds = mutableListOf(question.id)
        state.lastSubject = question.subject
        Log.i(TAG, "按新年级重新出题：${question.grade}年级 ${question.subject}")
        return StateStore.save(state)
    }

    /**
     * 处理一次选择。
     * @param displayIndex 屏幕上第几个选项（0-based），会经 optionOrder 映射回原始下标。
     */
    fun answer(displayIndex: Int): Result {
        val state = StateStore.load()
        val question = QuestionBank.byId(state.currentQuestionId) ?: return Result.Broken

        val originalIndex = state.optionOrder.getOrNull(displayIndex) ?: return Result.Broken
        val correct = originalIndex == question.answer

        if (correct) {
            Settings.recordCorrect(question.grade)
            Settings.recordAnswer(question.subject, question.grade, true)
            state.pending = false
            state.currentQuestionId = ""
            state.wrongCount = 0
            state.totalElapsedMs = 0L
            // 学霸模式连续答题：去重池保留，避免刚答过的题下一题又冒出来
            if (!Settings.studyMode) state.askedIds.clear()
            state.watchAccumMs = 0L
            StateStore.save(state)
            return Result.Correct(question)
        }

        Settings.recordWrong(question.grade)
        Settings.recordAnswer(question.subject, question.grade, false)
        state.wrongCount += 1

        // 先落盘（wrongCount / 统计），题目保持不变，等 UI 揭示完再换题
        StateStore.save(state)
        val correctDisplay = state.optionOrder.indexOf(question.answer)
        return Result.Wrong(question, displayIndex, correctDisplay, state.wrongCount)
    }

    /**
     * 答错讲完之后换到下一题（[Result.Wrong] 的后续动作）。
     * @return 新题信息；题库被抽干返回 null
     */
    fun moveToNext(): Result.Next? {
        val state = StateStore.load()
        if (!state.pending) return null

        var next = QuestionPicker.pickNext(state)
        if (next == null) {
            // 题池抽干：清空去重池再抽一次
            state.askedIds.clear()
            next = QuestionPicker.pickNext(state) ?: run {
                Log.w(TAG, "题库为空，无法换题")
                return null
            }
        }

        // 换到新题：错题次数与本题用时都归零，
        // 否则新题会带着上一题的「已连错 N 次」和用时，统计与提示都会失真
        state.wrongCount = 0
        state.totalElapsedMs = 0L
        state.currentQuestionId = next.id
        state.optionOrder = QuestionPicker.randomOrder()
        state.lastSubject = next.subject
        if (next.id !in state.askedIds) state.askedIds.add(next.id)

        StateStore.save(state)
        Log.i(TAG, "答错讲解后换题 -> ${next.subject} ${next.grade}年级")
        return Result.Next(next, state.optionOrder, state.wrongCount)
    }

    /**
     * 长时间无操作自动换题。
     *
     * 语义上等价于「答错一次换下一题」，但**不累计 wrongCount、不记答错统计**：
     * 无操作不是答题错误，只是防止同一道题干挂到烧屏。pending 保持不变，
     * 唯一出口仍是答对或家长 PIN。
     *
     * @return 新题信息；题库空或当前不在 pending 状态返回 null
     */
    fun replaceByTimeout(): Result.Next? {
        val state = StateStore.load()
        if (!state.pending) return null

        var next = QuestionPicker.pickNext(state)
        if (next == null) {
            state.askedIds.clear()
            next = QuestionPicker.pickNext(state)
            if (next == null) {
                Log.w(TAG, "题库为空，无法换题")
                return null
            }
        }

        // 超时换题同样是「换了一道新题」，本题用时归零
        state.totalElapsedMs = 0L
        state.currentQuestionId = next.id
        state.optionOrder = QuestionPicker.randomOrder()
        state.lastSubject = next.subject
        if (next.id !in state.askedIds) state.askedIds.add(next.id)

        StateStore.save(state)
        Settings.recordIdleSwap()
        return Result.Next(next, state.optionOrder, state.wrongCount)
    }

    /**
     * 守护被家长关掉：作废遗留 pending，不计入「家长解锁」统计。
     *
     * 关闭守护等于结束管控，若还留着 pending，孩子（甚至家长自己）从桌面点开应用
     * 仍会被 LockTask 锁住要求答题，属于明显的不一致。
     */
    fun clearPendingForDisabled() {
        val state = StateStore.load()
        if (!state.pending) return
        state.pending = false
        state.currentQuestionId = ""
        state.wrongCount = 0
        state.totalElapsedMs = 0L
        state.askedIds.clear()
        state.watchAccumMs = 0L
        StateStore.save(state)
        Log.i(TAG, "守护已关闭，作废遗留 pending")
    }

    /** 家长 PIN 解除本轮 */
    fun unlockByParent() {
        val state = StateStore.load()
        state.pending = false
        state.currentQuestionId = ""
        state.wrongCount = 0
        state.totalElapsedMs = 0L
        state.askedIds.clear()
        state.watchAccumMs = 0L
        StateStore.save(state)
        Settings.recordUnlock()
    }

    /** 累计答题耗时（由 UI 定时调用，内存累加，跟随下一次落盘写入） */
    fun accumulateElapsed(ms: Long) {
        val state = StateStore.load()
        if (!state.pending) return
        state.totalElapsedMs += ms
    }
}
