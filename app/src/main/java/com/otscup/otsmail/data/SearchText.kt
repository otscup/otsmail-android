package com.otscup.otsmail.data

/**
 * 本地 FTS 的中文分词辅助（纯函数，单测覆盖）。
 *
 * SQLite FTS4 的 unicode61 会按「非字母数字」切词，一整句中文会被当成一个 token，
 * 结果搜「会议」搜不到「明天的会议安排」。这里在入库前把 CJK 字符拆成单字 token，
 * 拉丁字母/数字仍按词保留。
 *
 * 查询侧优先用短语（"发 票"）保证词边界，短语无结果再退回单字 AND（"发" AND "票"）
 * 以提高弱网/口语化输入的召回率；两者都由 [matchPhrase] / [matchAnd] 生成。
 */
internal object SearchText {

    fun isCjk(ch: Char): Boolean {
        val c = ch.code
        return (c in 0x3400..0x4DBF) || (c in 0x4E00..0x9FFF) ||
            (c in 0xF900..0xFAFF) || (c in 0x3040..0x30FF) ||
            (c in 0xAC00..0xD7AF)
    }

    /** 入库文本：CJK 逐字加空格，拉丁按词小写；标点全部变空格。 */
    fun indexable(text: String): String {
        if (text.isBlank()) return ""
        val sb = StringBuilder(text.length + text.length / 2)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                isCjk(ch) -> {
                    sb.append(' ').append(ch).append(' ')
                    i++
                }
                ch.isLetterOrDigit() -> {
                    val start = i
                    while (i < text.length) {
                        val c = text[i]
                        if (isCjk(c) || !c.isLetterOrDigit()) break
                        i++
                    }
                    sb.append(' ').append(text.substring(start, i).lowercase()).append(' ')
                }
                else -> {
                    sb.append(' ')
                    i++
                }
            }
        }
        return sb.toString().trim().replace(Regex("\\s+"), " ")
    }

    /**
     * 短语查询：连续 CJK 作为phrase（"发 票"），拉丁词加前缀星号。
     * 词边界严格，通常没有噪音。
     */
    fun matchPhrase(raw: String): String {
        val parts = ArrayList<String>()
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            when {
                isCjk(ch) -> {
                    val start = i
                    while (i < raw.length && isCjk(raw[i])) i++
                    val run = raw.substring(start, i).toCharArray().joinToString(" ")
                    parts.add("\"$run\"")
                }
                ch.isLetterOrDigit() -> {
                    val start = i
                    while (i < raw.length && !isCjk(raw[i]) && raw[i].isLetterOrDigit()) i++
                    // FTS4 的前缀星号必须写在引号外，写成 "word"* 在部分版本会被当成普通 token
                    parts.add("${raw.substring(start, i).lowercase()}*")
                }
                else -> i++
            }
        }
        // FTS4 用空白分隔即隐式 AND；显式 AND 会被当成普通 token（不同版本行为不一致）
        return parts.joinToString(" ")
    }

    /**
     * 单字 AND 查询：短语没命中时兜底，允许「发票」命中「发货发票说明」这类跨词内容。
     * 纯拉丁输入与短语查询相同，不必重复执行。
     */
    fun matchAnd(raw: String): String {
        val tokens = indexable(raw).split(' ').filter { it.isNotBlank() }.distinct()
        if (tokens.isEmpty()) return ""
        return tokens.joinToString(" ") { token ->
            // CJK 单字不加前缀（单字本身已是完整 token）；拉丁词保留前缀匹配
            if (token.length == 1 && isCjk(token[0])) "\"$token\"" else "$token*"
        }
    }

    /** 输入里是否含 CJK：只有含 CJK 时才值得在短语失败后再跑一次 AND。 */
    fun hasCjk(raw: String): Boolean = raw.any { isCjk(it) }
}
