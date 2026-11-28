package com.kmika.tvquiz.data

import com.kmika.tvquiz.core.RuntimeState
import com.kmika.tvquiz.core.Settings
import kotlin.random.Random

/**
 * 选题策略：
 * 1. 家长设的「起始年级~结束年级」是抽题区间（Settings.minGrade..Settings.mainGrade），
 *    只出区间内的题：选 2~4 年级就只出 2、3、4 年级，一年级和五六年级都不参与；
 * 2. 三科轮换（语文 -> 数学 -> 英语），避免连续出同一科；
 * 3. 本轮内去重；该范围内该科一轮刷完后自动清掉这一批的答题记录，从头再来；
 * 4. 仅当区间内某科确实没有题目时，才退到全库同科兜底（正常不会发生）。
 */
object QuestionPicker {

    private val SUBJECT_ORDER = listOf(
        Settings.SUBJECT_CHINESE,
        Settings.SUBJECT_MATH,
        Settings.SUBJECT_ENGLISH,
        Settings.SUBJECT_PHYSICS,
        Settings.SUBJECT_CHEMISTRY,
        Settings.SUBJECT_BIOLOGY,
        Settings.SUBJECT_HISTORY,
        Settings.SUBJECT_GEOGRAPHY,
        Settings.SUBJECT_POLITICS
    )

    fun pickNext(state: RuntimeState): Question? {
        // 题库仍在后台加载：返回 null 表示「暂时没题」，不是「题库为空」，调用方需自行区分
        if (!QuestionBank.isReady()) return null
        val subjects = Settings.enabledSubjects()
        if (subjects.isEmpty()) return null

        val rotated = nextSubject(state.lastSubject, subjects)
        val ordered = listOf(rotated) + subjects.filter { it != rotated }

        for (subject in ordered) {
            pickForSubject(state, subject)?.let { return it }
        }

        return null
    }

    private fun pickForSubject(state: RuntimeState, subject: String): Question? {
        val low = Settings.minGrade
        val high = Settings.mainGrade
        val pool = QuestionBank.candidatesInRange(low, high, subject)
        if (pool.isNotEmpty()) {
            val exclude = state.askedIds.toHashSet()
            val fresh = pool.filter { it.id !in exclude }
            if (fresh.isNotEmpty()) return fresh[Random.nextInt(fresh.size)]

            // 该区间该科一轮刷完：清掉这批去重标记，重新开始新一轮
            val ids = HashSet<String>(pool.size * 2)
            pool.mapTo(ids) { it.id }
            state.askedIds.removeAll(ids)
            return pool[Random.nextInt(pool.size)]
        }

        // 兜底：只在同一学段内找（小学 1~6 / 初中 7~9），绝不跨学段错抽
        // （例：家长设 1~3 年级，不能因为物理只有初中题就突然出初中物理）
        val junior = Settings.isJuniorGrade(low)
        val seg = if (junior) (7..9) else (1..6)
        for (g in seg) {
            if (g in low..high) continue
            val backup = QuestionBank.candidates(g, subject)
            if (backup.isEmpty()) continue
            val exclude = state.askedIds.toHashSet()
            val fresh = backup.filter { it.id !in exclude }
            if (fresh.isNotEmpty()) return fresh[Random.nextInt(fresh.size)]
            return backup[Random.nextInt(backup.size)]
        }
        return null
    }

    private fun nextSubject(last: String, enabled: List<String>): String {
        val order = SUBJECT_ORDER.filter { it in enabled }
        if (order.isEmpty()) return enabled.first()
        val idx = order.indexOf(last)
        return order[(idx + 1) % order.size]
    }

    /** 生成 0..3 的随机排列，用于选项乱序（结果会被冻结进状态） */
    fun randomOrder(): List<Int> {
        val base = mutableListOf(0, 1, 2, 3)
        base.shuffle(Random.Default)
        return base
    }
}
