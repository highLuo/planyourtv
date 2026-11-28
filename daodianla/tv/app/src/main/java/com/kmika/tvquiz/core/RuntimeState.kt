package com.kmika.tvquiz.core

/**
 * 运行时状态快照。所有字段都会随 [StateStore.save] 一起原子落盘，
 * 目的是保证「弹窗未结束时断电重启」能原样恢复。
 */
data class RuntimeState(
    /** 单调递增序号，A/B 双槽中取较大者 */
    var seq: Long = 0L,

    /** 是否存在未完成的弹窗 */
    var pending: Boolean = false,

    /** 本轮弹窗会话 id */
    var sessionId: String = "",

    /** 弹窗唤起时间（wall clock） */
    var pendingSince: Long = 0L,

    /** 触发时的开机次数，用于判断是否发生过重启 */
    var triggerBootCount: Int = -1,

    /** 当前题目 id（冻结，重启后原题重现） */
    var currentQuestionId: String = "",

    /** 选项显示顺序：index 为屏幕位置，value 为原始选项下标 */
    var optionOrder: List<Int> = listOf(0, 1, 2, 3),

    /** 本轮连错次数，跨重启累计 */
    var wrongCount: Int = 0,

    /** 本轮答题累计耗时 */
    var totalElapsedMs: Long = 0L,

    /** 本轮已出现过的题目 id，用于去重 */
    var askedIds: MutableList<String> = mutableListOf(),

    /** 本轮弹窗期间断电/重启次数（仅统计，不做惩罚） */
    var powerCutDuringQuiz: Int = 0,

    /** 本次观看累计毫秒（不含息屏、不含关机） */
    var watchAccumMs: Long = 0L,

    /** 历史最大 wall clock，用于识别系统时间被回拨 */
    var lastMaxWallClock: Long = 0L,

    /** 上一次出题科目，用于三科轮换 */
    var lastSubject: String = "",

    /** 上一次落盘时的开机次数 */
    var lastBootCount: Int = -1
)
