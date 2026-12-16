package com.screentext.scanner.data

import android.content.ContentValues
import android.content.Context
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
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append(trimmed)
            }
        }
        return sb.toString()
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
