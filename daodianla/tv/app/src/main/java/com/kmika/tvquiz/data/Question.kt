package com.kmika.tvquiz.data

/**
 * 一道四选一题目。字段与题库 JSON 一一对应，`grade` 支持 1~6。
 */
data class Question(
    val id: String,
    val subject: String,
    val grade: Int,
    val term: String,
    val edition: String,
    val unit: String,
    val difficulty: Int,
    val stem: String,
    val options: List<String>,
    val answer: Int,
    val explain: String,
    /** 本题关联的知识点标签（1~3 个，只点考点不给答案），右侧提示卡以胶囊形式展示。 */
    val points: List<String> = emptyList(),
    /** 提示卡引导语：一句话讲思路，不给答案。 */
    val hint: String = "",
    /** 旧版题库字段，仅为兼容保留。 */
    val tip: String = ""
) {

    /** 本题关联的知识点标签；题库缺失时按学科给一组通用考点。 */
    fun knowledgePoints(): List<String> {
        if (points.isNotEmpty()) return points
        return when (subject) {
            "chinese" -> listOf("字词基础", "课文理解")
            "math" -> listOf("计算能力", "概念理解")
            "english" -> listOf("词汇积累", "句型运用")
            else -> listOf("基础积累", "题意理解")
        }
    }

    /** 提示卡引导语：优先 hint，其次旧版 tip，最后按学科兜底。 */
    fun hintText(): String {
        if (hint.isNotBlank()) return hint
        if (tip.isNotBlank()) return tip
        return when (subject) {
            "chinese" -> "读题先抓关键词，再回原文找依据。"
            "math" -> "先看清问什么，再想用哪个公式或性质。"
            "english" -> "先判断考的是词义、语法还是句型。"
            else -> "慢慢读题，把条件圈出来再推理。"
        }
    }

    fun subjectName(): String = when (subject) {
        "chinese" -> "语文"
        "math" -> "数学"
        "english" -> "英语"
        "physics" -> "物理"
        "chemistry" -> "化学"
        "biology" -> "生物"
        "history" -> "历史"
        "geography" -> "地理"
        "politics" -> "道法"
        else -> subject
    }

    fun gradeLabel(): String {
        val stage = if (grade in 7..9) "初中" else "小学"
        val local = when (grade) {
            7 -> "七年级"
            8 -> "八年级"
            9 -> "九年级"
            else -> "${grade}年级"
        }
        return "$stage$local$term"
    }

    fun tagLine(): String = "${subjectName()} · ${gradeLabel()}"

    fun isUsable(): Boolean =
        options.size >= 2 && answer in options.indices && stem.isNotBlank()
}
