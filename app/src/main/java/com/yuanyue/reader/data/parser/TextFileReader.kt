package com.yuanyue.reader.data.parser

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

object TextFileReader {
    private val gbk: Charset = Charset.forName("GBK")

    /**
     * 只解码一次：先按 UTF-8 严格解码，失败再回退 GBK。
     * 旧实现会先把整本书 UTF-8 解码一遍做校验，再解码第二遍，超大 TXT 会多占用一倍内存和时间。
     */
    fun readSmart(file: File): String {
        val bytes = file.readBytes()
        if (bytes.isEmpty()) return ""
        val start = if (
            bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            3
        } else {
            0
        }
        val buffer = ByteBuffer.wrap(bytes, start, bytes.size - start)
        return try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(buffer).toString()
        } catch (_: CharacterCodingException) {
            runCatching {
                String(bytes, start, bytes.size - start, gbk)
            }.getOrElse {
                String(bytes, start, bytes.size - start, StandardCharsets.UTF_8)
            }
        }
    }
}
