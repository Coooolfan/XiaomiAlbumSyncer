package com.coooolfan.xiaomialbumsyncer.utils

import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.LongAdder

internal fun InputStream.copyDownloadTo(outputStream: OutputStream) {
    val progress = DownloadProgress.current()
    val buffer = ByteArray(32 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        outputStream.write(buffer, 0, count)
        progress?.written(count)
    }
}

/** 每次同步独享一个计量器。以单调时钟和定长时间桶统计最近 5 秒。 */
internal class DownloadProgress(
    val budget: DownloadBudget = DownloadBudget(false, 8),
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private class Bucket(val tick: Long, val bytes: LongAdder = LongAdder())
    private val start = nanoTime()
    private val buckets = arrayOfNulls<Bucket>(20)
    @Volatile private var latest = Bucket(0).also { buckets[0] = it }
    private val total = LongAdder()
    private val active = AtomicInteger()

    data class Snapshot(val downloadedBytes: Long, val bytesPerSecond: Long, val activeDownloads: Int)

    suspend fun <T> transfer(download: () -> T): T = budget.run(total::sum) { track(download) }

    // 只在同步调用栈中绑定，不能跨协程挂起点。
    fun <T> track(download: () -> T): T {
        val previous = current.get()
        current.set(this)
        active.incrementAndGet()
        try {
            return download()
        } finally {
            active.decrementAndGet()
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    // 写盘后立刻计数。多个下载复用同一时间桶，仅轮换桶时需要加锁。
    fun written(count: Int) {
        val tick = (nanoTime() - start) / BUCKET_NANOS
        val current = latest
        val bucket = if (current.tick >= tick) current else rotate(tick)
        total.add(count.toLong())
        bucket.bytes.add(count.toLong())
    }

    @Synchronized
    private fun rotate(tick: Long): Bucket {
        if (latest.tick >= tick) return latest
        val bucket = Bucket(tick)
        buckets[(tick % buckets.size).toInt()] = bucket
        latest = bucket
        return bucket
    }

    @Synchronized
    fun snapshot(): Snapshot {
        val elapsed = nanoTime() - start
        val tick = elapsed / BUCKET_NANOS
        var recent = 0L
        for (bucket in buckets) {
            if (bucket != null && tick - bucket.tick < buckets.size) recent += bucket.bytes.sum()
        }
        val seconds = elapsed.coerceIn(1_000_000_000L, BUCKET_NANOS * buckets.size) / 1e9
        return Snapshot(total.sum(), (recent / seconds).toLong(), active.get())
    }

    companion object {
        private const val BUCKET_NANOS = 250_000_000L
        private val current = ThreadLocal<DownloadProgress>()
        fun current(): DownloadProgress? = current.get()
    }
}
