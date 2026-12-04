package com.otscup.otsmail

import com.otscup.otsmail.data.UpdateException
import com.otscup.otsmail.data.updateErrorText
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/** 更新流程的失败文案：技术异常不能原样丢给用户。 */
class UpdateErrorMessageTest {

    @Test
    fun `网络异常给中文提示而不是英文技术信息`() {
        assertEquals(
            "网络连接失败，请检查网络后重试",
            updateErrorText(IOException("Unable to resolve host \"api.github.com\""), "兜底"),
        )
        assertEquals(
            "网络连接失败，请检查网络后重试",
            updateErrorText(SocketTimeoutException("timeout"), "兜底"),
        )
    }

    @Test
    fun `已有的可读错误原样保留`() {
        assertEquals(
            "安装包校验失败（sha256 不一致），已拒绝安装",
            updateErrorText(UpdateException("安装包校验失败（sha256 不一致），已拒绝安装"), "兜底"),
        )
    }

    @Test
    fun `没有 message 的异常回退到兜底文案`() {
        assertEquals("兜底", updateErrorText(RuntimeException(), "兜底"))
        assertEquals("兜底", updateErrorText(UpdateException(""), "兜底"))
    }
}
