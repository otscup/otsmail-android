package com.otscup.otsmail

import com.otscup.otsmail.data.Api
import com.otscup.otsmail.data.ShareFileInfo
import com.otscup.otsmail.data.ShareLimits
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 文件柜列表字段解析与分享转写信的体积/数量规则。 */
class FileCabinetAndShareTest {

    @Test
    fun `parseCabinetFiles keeps server field names and both sources`() {
        val json = JSONObject(
            """
            {
              "total": 2,
              "list": [
                {
                  "id": "email:12",
                  "source": "email",
                  "attId": 12,
                  "fileId": 0,
                  "filename": "report.pdf",
                  "mimeType": "application/pdf",
                  "size": 2048,
                  "type": "pdf",
                  "createTime": "2026-12-01 08:00:00",
                  "emailId": 99,
                  "accountId": 1,
                  "subject": "月度报告",
                  "shareCount": 1,
                  "activeShareCount": 1,
                  "viewCount": 7,
                  "downloadCount": 3,
                  "url": "/attachments/abc?uid=1&exp=2&sig=x"
                },
                {
                  "id": "upload:8",
                  "source": "upload",
                  "attId": 0,
                  "fileId": 8,
                  "filename": "photo.png",
                  "mimeType": "image/png",
                  "size": 4096,
                  "type": "image",
                  "createTime": "2026-12-02 09:00:00",
                  "emailId": 0,
                  "subject": "",
                  "activeShareCount": 0,
                  "viewCount": 0,
                  "downloadCount": 0,
                  "url": "/attachments/def"
                }
              ]
            }
            """.trimIndent(),
        )
        val (list, total) = Api.parseCabinetFiles(json)
        assertEquals(2L, total)
        assertEquals(2, list.size)
        assertEquals("email", list[0].source)
        assertEquals(12L, list[0].attId)
        assertEquals(99L, list[0].emailId)
        assertEquals("月度报告", list[0].subject)
        assertEquals(7, list[0].viewCount)
        assertEquals(3, list[0].downloadCount)
        assertEquals(1, list[0].activeShareCount)
        assertEquals("upload", list[1].source)
        assertEquals(8L, list[1].fileId)
        assertEquals("image", list[1].type)
    }

    @Test
    fun `parseCabinetFiles tolerates missing id and total`() {
        val json = JSONObject(
            """{"list":[{"source":"upload","fileId":5,"attId":0,"filename":"a.txt","size":1}]}""",
        )
        val (list, total) = Api.parseCabinetFiles(json)
        assertEquals(1, list.size)
        assertEquals(0L, total)
        assertEquals("upload:5", list[0].id)
        assertEquals("other", list[0].type)
    }

    @Test
    fun `pickForMail rejects oversize file`() {
        val pick = ShareLimits.pickForMail(
            listOf(
                ShareFileInfo("a", "small.jpg", 1L * 1024 * 1024),
                ShareFileInfo("b", "big.jpg", 6L * 1024 * 1024),
            ),
        )
        assertEquals(listOf("a"), pick.accepted.map { it.uri })
        assertEquals(listOf("b"), pick.tooLarge.map { it.uri })
        assertTrue(pick.overTotal.isEmpty())
        assertTrue(pick.overCount.isEmpty())
    }

    @Test
    fun `pickForMail rejects files beyond ten megabyte total`() {
        val pick = ShareLimits.pickForMail(
            listOf(
                ShareFileInfo("a", "a.jpg", 4L * 1024 * 1024),
                ShareFileInfo("b", "b.jpg", 4L * 1024 * 1024),
                ShareFileInfo("c", "c.jpg", 4L * 1024 * 1024),
            ),
        )
        assertEquals(listOf("a", "b"), pick.accepted.map { it.uri })
        assertEquals(listOf("c"), pick.overTotal.map { it.uri })
    }

    @Test
    fun `pickForMail rejects more than ten files`() {
        val files = (1..12).map { ShareFileInfo("u$it", "f$it.txt", 1024L) }
        val pick = ShareLimits.pickForMail(files)
        assertEquals(ShareLimits.MAIL_MAX_FILES, pick.accepted.size)
        assertEquals(listOf("u11", "u12"), pick.overCount.map { it.uri })
    }

    @Test
    fun `unknown size passes through to compose validation`() {
        val pick = ShareLimits.pickForMail(listOf(ShareFileInfo("u", "unknown.bin", -1L)))
        assertEquals(1, pick.accepted.size)
        assertTrue(pick.rejected.isEmpty())
    }
}
