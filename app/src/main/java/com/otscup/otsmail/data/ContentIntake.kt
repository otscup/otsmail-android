package com.otscup.otsmail.data

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException

/** content:// 内容超过调用方允许的上限。 */
class ContentTooLargeException(val limitBytes: Long) : Exception("文件超过 ${limitBytes / 1024 / 1024}MB")

/**
 * 读取 content:// 的全部字节，但绝不读超过 [limitBytes]（多读 1 字节用于判定超限）。
 *
 * 分享 Intent 和第三方 provider 给出的 SIZE 可以是 -1，甚至与实际内容不符；
 * 直接 `readBytes()` 会把整份（可能是无限流）读进内存，低端机直接 OOM。
 * 权限不足 / 文件不存在继续抛 [SecurityException] / [FileNotFoundException]，由调用方转提示。
 */
fun readContentBytesCapped(ctx: Context, uri: Uri, limitBytes: Long): ByteArray {
    val stream = ctx.contentResolver.openInputStream(uri) ?: throw FileNotFoundException("无法打开文件")
    stream.use { input ->
        val out = ByteArrayOutputStream(64 * 1024)
        val buf = ByteArray(32 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > limitBytes) throw ContentTooLargeException(limitBytes)
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
