package com.otscup.otsmail

import com.otscup.otsmail.data.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 版本比较只看换算后的 versionCode：tag → code 规则必须与构建脚本一致。 */
class UpdateVersionTest {

    @Test
    fun `正式 tag 换算成 versionCode`() {
        assertEquals(316L, UpdateChecker.versionCodeOfTag("v0.3.16"))
        assertEquals(317L, UpdateChecker.versionCodeOfTag("v0.3.17"))
        assertEquals(10000L, UpdateChecker.versionCodeOfTag("v1.0.0"))
        assertEquals(12345L, UpdateChecker.versionCodeOfTag("v1.23.45"))
    }

    @Test
    fun `非正式 tag 不参与更新`() {
        assertNull(UpdateChecker.versionCodeOfTag("web-v0.3.16"))
        assertNull(UpdateChecker.versionCodeOfTag("v0.3.16-dev.9"))
        assertNull(UpdateChecker.versionCodeOfTag("v0.3"))
        assertNull(UpdateChecker.versionCodeOfTag("0.3.16"))
    }

    @Test
    fun `新版本判定基于 versionCode 而不是字符串`() {
        // 字段串排序会认为 "0.3.9" > "0.3.16"，versionCode 不会
        assertTrue(UpdateChecker.versionCodeOfTag("v0.3.16")!! > UpdateChecker.versionCodeOfTag("v0.3.9")!!)
    }
}
