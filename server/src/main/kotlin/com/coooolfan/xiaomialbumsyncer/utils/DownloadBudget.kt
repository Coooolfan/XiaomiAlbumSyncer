package com.coooolfan.xiaomialbumsyncer.utils

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger

/** 所有任务先取得各自的名额，最后再争用全局名额，等待时不阻塞 IO 线程。 */
internal class SharedDownloads(maximum: Int = 50, autoMaximum: Int = 32) {
    private val all = Semaphore(maximum)
    private val automatic = Semaphore(autoMaximum)

    suspend fun <T> run(adaptive: Boolean, block: () -> T): T =
        if (adaptive) automatic.withPermit { all.withPermit { block() } }
        else all.withPermit { block() }
}

internal class DownloadBudget(
    val adaptive: Boolean,
    manual: Int,
    private val shared: SharedDownloads? = GLOBAL,
    private val nanoTime: () -> Long = System::nanoTime,
    private val busy: () -> Boolean = ::underPressure,
) {
    val workers = if (adaptive) MAX else manual.coerceIn(1, 50)
    @Volatile var limit = if (adaptive) 16 else workers
        private set
    private val permits = Semaphore(workers, workers - limit)
    private val running = AtomicInteger()
    private var retiring = 0
    private var started: Long? = null
    private var previousBytes = 0L
    private var previousRate = 0.0
    private var probing = false
    private var cooldown = 0

    suspend fun <T> run(bytes: () -> Long, block: () -> T): T {
        permits.acquire()
        try {
            if (shared == null) return block()
            return shared.run(adaptive) transfer@{
                if (!adaptive) return@transfer block()
                val active = running.incrementAndGet()
                var success = false
                try {
                    synchronized(this) { if (started == null) started = nanoTime() }
                    block().also { success = true }
                } finally {
                    val concurrent = running.getAndDecrement()
                    sample(maxOf(active, concurrent), success, bytes)
                }
            }
        } finally {
            synchronized(this) {
                // 缩容只回收空闲及后续归还的名额，绝不中断正在写入的文件。
                if (retiring > 0) retiring-- else permits.release()
            }
        }
    }

    @Synchronized
    private fun sample(active: Int, success: Boolean, bytes: () -> Long) {
        val now = nanoTime()
        val elapsed = now - (started ?: return)
        if (elapsed < WINDOW && (success || cooldown > 0)) return
        val total = bytes()
        val rate = (total - previousBytes).toDouble() / elapsed.coerceAtLeast(1)
        val saturated = active * 4 >= limit * 3
        val next = when {
            !success -> limit / 2
            busy() -> limit - 4
            !saturated || rate <= 0 -> limit
            previousRate > 0 && rate < previousRate * 0.80 -> limit - 4
            probing && rate < previousRate * 1.05 -> limit - 4
            cooldown > 0 -> limit
            else -> limit + 4
        }.coerceIn(MIN, MAX)
        cooldown = if (next < limit || !success) 3 else (cooldown - 1).coerceAtLeast(0)
        probing = next > limit
        previousRate = if (saturated && success && next >= limit) rate else 0.0
        started = now
        previousBytes = total
        if (next < limit) repeat(limit - next) { if (!permits.tryAcquire()) retiring++ }
        if (next > limit) repeat(next - limit) {
            if (retiring > 0) retiring-- else permits.release()
        }
        limit = next
    }

    private companion object {
        const val MIN = 4
        const val MAX = 32
        const val WINDOW = 400_000_000L
        val GLOBAL = SharedDownloads()
        val os by lazy {
            runCatching { ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean }.getOrNull()
        }

        fun underPressure(): Boolean {
            val jvm = Runtime.getRuntime()
            if (jvm.totalMemory() - jvm.freeMemory() > jvm.maxMemory() * 0.85) return true
            // 部分 UGOS 沙箱缺少 /proc，负值或不可用的负载读数不参与调节。
            return runCatching { (os?.cpuLoad ?: -1.0) >= 0.85 }.getOrDefault(false)
        }
    }
}
