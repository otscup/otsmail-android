package com.otscup.otsmail.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTextTest {

    @Test
    fun indexableSplitsCjkAndKeepsLatinWords() {
        assertEquals("明 天 的 会 议", SearchText.indexable("明天的会议"))
        assertEquals("meeting 明 天", SearchText.indexable("Meeting 明天"))
        // 标点只当分隔符，不产生空 token
        assertEquals("发 票 2026", SearchText.indexable("发票, 2026！"))
    }

    @Test
    fun phraseQueryKeepsWordBoundary() {
        assertEquals("\"发 票\"", SearchText.matchPhrase("发票"))
        assertEquals("invoice*", SearchText.matchPhrase("Invoice"))
        assertEquals("invoice* \"发 票\"", SearchText.matchPhrase("invoice 发票"))
    }

    @Test
    fun andQueryFallsBackToSingleChars() {
        assertEquals("\"发\" \"票\"", SearchText.matchAnd("发票"))
        assertEquals("invoice*", SearchText.matchAnd("invoice"))
        // FTS4 用空格隐式 AND；显式 AND 在部分 SQLite 版本会被当 token
        assertEquals("meet* invoice*", SearchText.matchAnd("meet invoice"))
    }

    @Test
    fun cjkDetection() {
        assertTrue(SearchText.hasCjk("abc会议"))
        assertFalse(SearchText.hasCjk("invoice 2026"))
    }
}
