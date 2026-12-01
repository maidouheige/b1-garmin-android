package com.example.b1garmin

import android.content.Context
import android.graphics.BitmapFactory

/**
 * Garmin 账号资料本地缓存（头像 + 显示名）。
 *
 * 背景：国际版账号头像存在 s3.amazonaws.com，国内网络经常连不上 443，
 * 每次启动都去下载 = 打开慢 + 大概率失败。所以策略改成：
 *  1. 打开 App 先读本地缓存立即显示（秒开）；
 *  2. 后台比对头像 URL / 名字，一致就不重复下载；
 *  3. 不一致才重新下载，成功后刷新缓存。
 * 缓存键按登录态隔离：登录时存，退出登录即清空。
 */
class AvatarCache(context: Context) {
    private val dir = context.filesDir
    private val imgFile get() = dir.resolve("avatar_cache.png")
    private val metaFile get() = dir.resolve("avatar_cache_meta.txt")

    /** 读本地缓存（文件不存在/损坏返回 null，不影响 App）。 */
    fun read(): Entry? {
        return try {
            if (!metaFile.exists() || !imgFile.exists()) return null
            val lines = metaFile.readText().lines()
            val url = lines.firstOrNull().orEmpty()
            val name = lines.getOrNull(1).orEmpty()
            if (url.isBlank()) return null
            val bytes = imgFile.readBytes()
            if (bytes.isEmpty()) return null
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            Entry(bmp, url, name)
        } catch (e: Exception) {
            null
        }
    }

    /** 写入本地缓存（头像下载成功后调用）。 */
    fun save(bitmap: android.graphics.Bitmap, url: String, name: String) {
        try {
            java.io.FileOutputStream(imgFile).use { out ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            }
            metaFile.writeText(url + "\n" + name)
        } catch (_: Exception) {
            // 缓存写失败只影响下次启动速度，静默即可
        }
    }

    /** 退出登录时清空，避免显示上一个账号的头像。 */
    fun clear() {
        try {
            imgFile.delete()
            metaFile.delete()
        } catch (_: Exception) {
        }
    }

    data class Entry(
        val bitmap: android.graphics.Bitmap,
        val url: String,
        val name: String,
    )
}
