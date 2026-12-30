package com.notice.android.ui

import android.content.Context
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache

/**
 * 进程级 Coil [ImageLoader] 惰性单例(I7):所有渲染点共用一个实例,才能共享内存/磁盘缓存,
 * 避免每处 new 出独立缓存。磁盘缓存固定落在 cacheDir/notice_img。
 *
 * 只用 applicationContext 构造 —— 单例不得持有 Activity(与 Markdown 单例同一条约束)。
 */
object NoticeImageLoader {

    @Volatile
    private var instance: ImageLoader? = null

    fun get(ctx: Context): ImageLoader {
        instance?.let { return it }
        return synchronized(this) {
            instance?.let { return it }
            val app = ctx.applicationContext
            ImageLoader.Builder(app)
                .memoryCache { MemoryCache.Builder(app).build() }
                .diskCache { DiskCache.Builder().directory(app.cacheDir.resolve("notice_img")).build() }
                .build()
                .also { instance = it }
        }
    }
}
