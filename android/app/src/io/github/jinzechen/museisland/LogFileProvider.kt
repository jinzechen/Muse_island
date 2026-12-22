package io.github.jinzechen.museisland

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * 日志分享的只读文件通道（2026-12-21 十四问）。
 *
 * 标准做法是 AndroidX 的 FileProvider，但这个包是 kotlinc 手工构建、
 * 没 Gradle 没 AndroidX，引 AAR 就破了「纯原生不引依赖」。自己写一个
 * 最小的 ContentProvider 顶上：只认 filesDir/logs 底下的文件，
 * 规范化路径验前缀（../ 穿不出去），只给读，清单里 exported=false
 * 加 grantUriPermissions，分享面板那一下才临时授权给用户点选的 App。
 */
class LogFileProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun resolve(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("no context")
        val base = File(ctx.filesDir, if (uri.pathSegments.firstOrNull() == "shared") "shared" else "logs").canonicalFile
        val segs = if (uri.pathSegments.firstOrNull() == "shared") uri.pathSegments.drop(1) else uri.pathSegments
        val name = segs.joinToString("/")
        val f = File(base, name).canonicalFile
        if (!f.path.startsWith(base.path + File.separator))
            throw FileNotFoundException("outside logs")
        return f
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode.contains("w")) throw FileNotFoundException("read only")
        val f = resolve(uri)
        if (!f.isFile) throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = resolve(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cur = MatrixCursor(cols)
        cur.addRow(cols.map { c ->
            when (c) {
                OpenableColumns.DISPLAY_NAME -> f.name
                OpenableColumns.SIZE -> if (f.isFile) f.length() else 0L
                else -> null
            }
        }.toTypedArray())
        return cur
    }

    override fun getType(uri: Uri): String =
        android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase())
            ?: if (uri.lastPathSegment?.endsWith(".md", true) == true) "text/markdown" else "application/octet-stream"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "io.github.jinzechen.museisland.logs"
        fun uriFor(fileName: String): Uri =
            Uri.parse("content://" + AUTHORITY + "/" + Uri.encode(fileName, "/"))
        fun sharedUriFor(fileName: String): Uri =
            Uri.parse("content://" + AUTHORITY + "/shared/" + Uri.encode(fileName, "/"))
    }
}
