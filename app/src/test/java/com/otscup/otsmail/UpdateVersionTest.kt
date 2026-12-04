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

    @Test
    fun `只从 Android 仓库的正式 v 标签里挑最新 APK`() {
        // 真实仓库返回结构：网页端是 web-v*，旧安卓是 android-v*，都没有正式 v* APK 资产；
        // 真正的 Android 正式版是 v0.3.17。之前把仓库地址指到网页仓库，这里会拿到 null。
        val body = """
            [
              {"tag_name":"web-v0.2.0","draft":false,"prerelease":false,"assets":[],"html_url":"https://github.com/otscup/otsmail/releases/tag/web-v0.2.0"},
              {"tag_name":"android-v0.2.3","draft":false,"prerelease":false,"assets":[{"name":"otsmail-0.2.3-release.apk","browser_download_url":"https://github.com/otscup/otsmail/releases/download/android-v0.2.3/otsmail-0.2.3-release.apk","size":10,"digest":"sha256:aa"}],"html_url":""},
              {"tag_name":"v0.3.9","draft":false,"prerelease":false,"assets":[{"name":"otsmail-0.3.9-release.apk","browser_download_url":"https://github.com/otscup/otsmail-android/releases/download/v0.3.9/otsmail-0.3.9-release.apk","size":20,"digest":"sha256:bb"}],"html_url":""},
              {"tag_name":"v0.3.17","draft":false,"prerelease":false,"assets":[{"name":"otsmail-0.3.17-release.apk","browser_download_url":"https://github.com/otscup/otsmail-android/releases/download/v0.3.17/otsmail-0.3.17-release.apk","size":30,"digest":"sha256:cc"}],"html_url":""},
              {"tag_name":"v0.3.18","draft":true,"prerelease":false,"assets":[{"name":"otsmail-0.3.18-release.apk","browser_download_url":"https://github.com/otscup/otsmail-android/releases/download/v0.3.18/otsmail-0.3.18-release.apk","size":40,"digest":"sha256:dd"}],"html_url":""}
            ]
        """.trimIndent()
        val release = UpdateChecker.parseGithubReleases(body)!!
        assertEquals("0.3.17", release.versionName)
        assertEquals(317L, release.versionCode)
        assertEquals("cc", release.sha256)
        assertEquals(30L, release.size)
    }

    @Test
    fun `没有可识别的正式 APK 时返回 null`() {
        val body = """
            [
              {"tag_name":"web-v0.2.0","draft":false,"prerelease":false,"assets":[],"html_url":""},
              {"tag_name":"android-v0.2.3","draft":false,"prerelease":false,"assets":[{"name":"otsmail-0.2.3-release.apk","browser_download_url":"https://github.com/otscup/otsmail/releases/download/android-v0.2.3/otsmail-0.2.3-release.apk","size":10}],"html_url":""}
            ]
        """.trimIndent()
        assertNull(UpdateChecker.parseGithubReleases(body))
    }
}
