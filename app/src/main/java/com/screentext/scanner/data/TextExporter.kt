package com.screentext.scanner.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ExportResult(
    val fileName: String,
    val internalFile: File,
    val publicDisplayPath: String,
    val pageCount: Int,
    val charCount: Int
)

/**
 * Progressive single-.txt file writer used during manual continuous capture:
 * every captured shot updates the exact same .txt file (both internal history and Documents/).
 */
class LiveTxtSession(
    private val context: Context,
    val fileName: String,
    val internalFile: File,
    private val publicUri: Uri?,
    val publicDisplayPath: String
) {
    @Synchronized
    fun writeContent(content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        internalFile.writeBytes(bytes)
        if (publicUri != null) {
            try {
                context.contentResolver.openOutputStream(publicUri, "wt")?.use { out ->
                    out.write(bytes)
                }
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    fun deleteIfEmpty() {
        try {
            if (internalFile.exists()) internalFile.delete()
        } catch (_: Exception) {
        }
        if (publicUri != null) {
            try {
                context.contentResolver.delete(publicUri, null, null)
            } catch (_: Exception) {
            }
        }
    }

    fun toExportResult(pageCount: Int, charCount: Int): ExportResult {
        return ExportResult(
            fileName = fileName,
            internalFile = internalFile,
            publicDisplayPath = publicDisplayPath,
            pageCount = pageCount,
            charCount = charCount
        )
    }
}

object TextExporter {

    private const val PUBLIC_SUBDIR = "ScreenTextScanner"
    private const val INTERNAL_SUBDIR = "scans"

    fun buildTextContent(pages: List<String>, includePageHeaders: Boolean): String {
        val sb = StringBuilder()
        pages.forEachIndexed { index, rawText ->
            val trimmed = rawText.trim()
            if (includePageHeaders) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append("========== Trang ${index + 1} ==========\n")
                sb.append(if (trimmed.isNotEmpty()) trimmed else "(Không có chữ)")
            } else if (trimmed.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n")
                sb.append(trimmed)
            }
        }
        return sb.toString()
    }

    /**
     * Merges a newly scanned vertical-scroll screen into accumulated lines,
     * removing overlapping boundary lines from the bottom of the previous screen.
     */
    fun mergeVerticalPageLines(accumulated: MutableList<String>, newPageText: String) {
        val newLines = newPageText
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (newLines.isEmpty()) return

        if (accumulated.isEmpty()) {
            accumulated.addAll(newLines)
            return
        }

        val maxOverlap = minOf(12, accumulated.size, newLines.size)

        // 1. Try matching suffix of accumulated with prefix of newLines (starting at index 0 or 1)
        for (startOffset in 0..minOf(1, newLines.size - 1)) {
            val remainingNew = newLines.size - startOffset
            val limit = minOf(maxOverlap, remainingNew)
            for (k in limit downTo 1) {
                var matched = true
                for (i in 0 until k) {
                    val prevLine = accumulated[accumulated.size - k + i]
                    val nextLine = newLines[startOffset + i]
                    if (!linesSimilar(prevLine, nextLine)) {
                        matched = false
                        break
                    }
                }
                if (matched) {
                    for (j in (startOffset + k) until newLines.size) {
                        accumulated.add(newLines[j])
                    }
                    return
                }
            }
        }

        // 2. Fallback: if no multi-line overlap found, append all lines
        accumulated.addAll(newLines)
    }

    private fun linesSimilar(a: String, b: String): Boolean {
        val na = normalizeForCompare(a)
        val nb = normalizeForCompare(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        if (na.length >= 4 && nb.length >= 4 && (na.contains(nb) || nb.contains(na))) {
            return true
        }
        val maxLen = maxOf(na.length, nb.length)
        val dist = levenshteinDistance(na, nb)
        return (maxLen - dist).toFloat() / maxLen.toFloat() >= 0.80f
    }

    private fun normalizeForCompare(s: String): String {
        return s.replace(Regex("[\\s\\p{P}]+"), "").lowercase(Locale.ROOT)
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = temp
            }
        }
        return dp[b.length]
    }

    fun exportToTxt(
        context: Context,
        pages: List<String>,
        includePageHeaders: Boolean
    ): ExportResult {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "scan_$timestamp.txt"
        val content = buildTextContent(pages, includePageHeaders)

        // 1. Always save inside app internal storage so history list works reliably
        val internalDir = getHistoryDir(context)
        val internalFile = File(internalDir, fileName)
        internalFile.writeText(content, Charsets.UTF_8)

        // 2. Also export to Documents/ScreenTextScanner/ via MediaStore (Android 10+)
        var publicPath = internalFile.absolutePath
        try {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOCUMENTS}/$PUBLIC_SUBDIR"
                )
            }
            val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                }
                publicPath = "Documents/$PUBLIC_SUBDIR/$fileName"
            }
        } catch (_: Exception) {
            // Fallback silently to internal file path if MediaStore write fails
        }

        return ExportResult(
            fileName = fileName,
            internalFile = internalFile,
            publicDisplayPath = publicPath,
            pageCount = pages.size,
            charCount = content.length
        )
    }

    fun createLiveSession(context: Context): LiveTxtSession {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "scan_$timestamp.txt"

        val internalDir = getHistoryDir(context)
        val internalFile = File(internalDir, fileName)

        var publicUri: Uri? = null
        var publicPath = internalFile.absolutePath
        try {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOCUMENTS}/$PUBLIC_SUBDIR"
                )
            }
            val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values)
            if (uri != null) {
                publicUri = uri
                publicPath = "Documents/$PUBLIC_SUBDIR/$fileName"
            }
        } catch (_: Exception) {
        }

        return LiveTxtSession(
            context = context.applicationContext,
            fileName = fileName,
            internalFile = internalFile,
            publicUri = publicUri,
            publicDisplayPath = publicPath
        )
    }

    fun getHistoryDir(context: Context): File {
        val dir = File(context.filesDir, INTERNAL_SUBDIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun listSavedFiles(context: Context): List<File> {
        val dir = getHistoryDir(context)
        return dir.listFiles { file -> file.isFile && file.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }
}
