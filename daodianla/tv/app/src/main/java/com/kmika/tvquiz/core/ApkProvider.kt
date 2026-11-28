package com.kmika.tvquiz.core

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * 极简 APK 文件提供者。
 *
 * 为什么不直接用 file:// ？Android 7.0 起对 targetSdk >= 24 的应用禁止 file:// 跨进程
 * 传递（FileUriExposedException），安装器必须拿 content://。
 * 本工程刻意不引入 AndroidX（老 TV ROM 兼容 + 包体积），所以不用 androidx 的 FileProvider，
 * 自己写一个只读、只暴露 [UPDATE_DIR] 下 .apk 的 ContentProvider。
 *
 * 安全约束：
 * - exported=false，只有拿到临时授权的安装器进程能读；
 * - 只认 uri 最后一段文件名（不允许路径分隔符），杜绝 ../ 穿越；
 * - 只暴露 [UPDATE_DIR] 目录内的文件（即 filesDir/update）。
 */
class ApkProvider : ContentProvider() {

    companion object {
        const val AUTHORITY_SUFFIX = ".apk"
        const val UPDATE_DIR = "update"
        const val MIME_APK = "application/vnd.android.package-archive"

        fun authority(packageName: String) = packageName + AUTHORITY_SUFFIX

        fun uriFor(packageName: String, file: File): Uri =
            Uri.parse("content://${authority(packageName)}/${file.name}")
    }

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("只读")
        val name = uri.lastPathSegment ?: throw FileNotFoundException("缺少文件名")
        if (!isSafeName(name)) throw FileNotFoundException("非法文件名")
        val ctx = context ?: throw FileNotFoundException("无上下文")
        val dir = File(ctx.filesDir, UPDATE_DIR)
        val file = File(dir, name)
        if (!file.exists() || file.length() <= 0) throw FileNotFoundException("文件不存在")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = MIME_APK

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    private fun isSafeName(name: String): Boolean =
        name.endsWith(".apk") &&
            !name.contains('/') &&
            !name.contains('\\') &&
            !name.contains("..")

    @Suppress("unused")
    private fun filesDirOf(ctx: Context) = File(ctx.filesDir, UPDATE_DIR)
}
