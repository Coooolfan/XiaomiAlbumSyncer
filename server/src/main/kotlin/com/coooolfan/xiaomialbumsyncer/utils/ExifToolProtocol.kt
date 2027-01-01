package com.coooolfan.xiaomialbumsyncer.utils

import java.io.FilterReader
import java.nio.file.Path

private val failedCondition = Regex("""\b\d+ files? failed condition\b""")
private val reservedOption = Regex("""-(?:execute\d*|stay_open|common_args|echo\d*|config|@|-?)""", RegexOption.IGNORE_CASE)
private val normalizedAssignment = Regex("""^-[\w:-]+#?(?:\s+[-+<]?=|[-+<]?= )""")

// ExifTool -@ 会忽略注释、空行并改写部分空白，协议控制参数也不能嵌入请求。
internal fun canUseStayOpen(tool: Path, args: List<String>): Boolean {
    val name = tool.fileName?.toString() ?: return false
    if (!name.equals("exiftool", ignoreCase = true) && !name.equals("exiftool.exe", ignoreCase = true)) return false
    return args.isNotEmpty() && args.none {
        it.isEmpty() || it.first().isWhitespace() || it.last().isWhitespace() || it.startsWith('#') ||
                '\n' in it || '\r' in it || '\u0000' in it || reservedOption.matches(it) ||
                normalizedAssignment.containsMatchIn(it)
    }
}

internal data class ExifToolReply(val status: Int, val output: String) {
    fun checkedOutput(failedConditionIsSuccess: Boolean): String {
        val skipped = failedConditionIsSuccess && status == 2 && failedCondition.containsMatchIn(output)
        if (status != 0 && !skipped) throw RuntimeException("ExifTool failed (exit code: $status): $output")
        return output
    }
}

// 一个会话独占一个进程。跨请求复用缓冲区，每个响应单独计数。
internal class ExifToolSession(val tool: Path, val process: Process) {
    private val writer = process.outputStream.bufferedWriter()
    private var remaining = 0
    private val reader = object : FilterReader(process.inputStream.reader()) {
        // 在 readLine 之前限制输出，防止异常工具发出永不换行的超长响应。
        override fun read(buffer: CharArray, offset: Int, length: Int): Int {
            val count = super.read(buffer, offset, length)
            check(count <= remaining) { "ExifTool output limit exceeded" }
            remaining -= count
            return count
        }
    }.buffered()

    fun exchange(args: List<String>, id: Long): ExifToolReply {
        args.forEach { writer.appendLine(it) }
        writer.appendLine("-echo3").appendLine("XAS-status-$id:\${status}").appendLine("-execute$id")
        writer.flush()

        remaining = 4 * 1024 * 1024
        val output = StringBuilder()
        while (true) {
            val line = reader.readLine() ?: error("Unexpected ExifTool EOF: ${output.toString().trim()}")
            if (line.startsWith("XAS-status-")) {
                val code = line.removePrefix("XAS-status-$id:").toIntOrNull()
                check(code != null && code >= 0 && reader.readLine() == "{ready$id}") { "Invalid ExifTool response" }
                return ExifToolReply(code, output.toString().trim())
            }
            check(!line.startsWith("{ready")) { "Missing ExifTool command status" }
            output.appendLine(line)
        }
    }
}
