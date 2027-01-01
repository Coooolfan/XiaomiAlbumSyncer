package com.coooolfan.xiaomialbumsyncer.utils

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

internal class ExifToolRunner(
    env: Map<String, String> = System.getenv(),
    private val timeoutMillis: Long = 120_000,
    private val scaleDelayMillis: Long = 500,
    idleMillis: Long = 20_000,
    spareIdleMillis: Long = 3_000,
) : AutoCloseable {
    private val bundled = env["UGAPP_INSTALL_DIR"]?.takeIf { env["APP_PLATFORM"] == "ugos" }
        ?.let { Path.of(it) }?.takeIf { it.isAbsolute }?.normalize()?.resolve("exif/exiftool")
    // launcher.go 将内置目录放在 PATH 首位，默认配置保存的是短命令名。
    private val defaultTool = bundled?.takeIf {
        env["PATH"]?.substringBefore(File.pathSeparator) == it.parent.toString() && Files.isExecutable(it)
    }

    private val sequence = AtomicLong()
    private val admission = ReentrantLock(true)
    private val primary = Slot(idleMillis)
    private val spare = Slot(spareIdleMillis)
    private val free = LinkedBlockingDeque<Slot>(2).apply {
        add(primary)
        add(spare)
    }
    private var contentionSince: Long? = null

    private val io = ThreadPoolExecutor(
        2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(2),
        Thread.ofPlatform().daemon().name("exiftool-io-", 1).factory(),
    ).apply { allowCoreThreadTimeOut(true) }
    private val reaper = ScheduledThreadPoolExecutor(
        1, Thread.ofPlatform().daemon().name("exiftool-idle").factory(),
    ).apply {
        removeOnCancelPolicy = true
        setKeepAliveTime(30, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }

    fun run(binPath: Path, args: List<String>, failedConditionIsSuccess: Boolean = false): String {
        val tool = if (binPath.toString() == "exiftool" && defaultTool != null) defaultTool else binPath
        val reuse = tool == bundled && canUseArgFile(args)
        val slot = acquire(reuse)
        try {
            val session = slot.take(reuse) ?: run {
                val options = if (reuse) listOf("-stay_open", "True", "-@", "-") else args
                ExifToolSession(ProcessBuilder(listOf(tool.toString()) + options).redirectErrorStream(true).start())
            }
            var parked = false
            try {
                val id = if (reuse) sequence.incrementAndGet() else null
                val output = execute(session, args, id).checkedOutput(failedConditionIsSuccess)
                if (reuse && session.process.isAlive) {
                    slot.park(session)
                    parked = true
                }
                return output
            } finally {
                // 写入结果不明时不重试，也不把未读完的响应留给下一项。
                if (!parked) session.process.stopTool()
            }
        } finally {
            if (slot === primary) free.addFirst(slot) else free.addLast(slot)
        }
    }

    // 只串行分配名额，执行时不持锁。持续排队超过阈值后才启动第二个常驻进程。
    private fun acquire(reuse: Boolean): Slot {
        admission.lockInterruptibly()
        try {
            val slot = if (reuse) free.takeFirst() else free.takeLast()
            if (!reuse || slot === primary || slot.warm) {
                contentionSince = null
                return slot
            }
            val now = System.nanoTime()
            val start = contentionSince ?: now.also { contentionSince = it }
            val delay = TimeUnit.MILLISECONDS.toNanos(scaleDelayMillis) - (now - start)
            val preferred = try {
                free.pollFirst(delay, TimeUnit.NANOSECONDS) ?: return slot
            } catch (e: InterruptedException) {
                free.addLast(slot)
                throw e
            }
            free.addLast(slot)
            return preferred
        } finally {
            admission.unlock()
        }
    }

    private fun execute(session: ExifToolSession, args: List<String>, id: Long?): ExifToolReply {
        // 管道读写都可能阻塞，超时覆盖发送、读取和单次进程退出。
        val task = io.submit<ExifToolReply> { session.exchange(args, id) }
        try {
            return task.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw RuntimeException("ExifTool timeout", e)
        } catch (e: ExecutionException) {
            // 内置启动器可能在读 stdin 之前退出，优先保留实际退出码（如 126）。
            val process = session.process
            val cause = e.cause ?: e
            if (process.waitFor(200, TimeUnit.MILLISECONDS) && process.exitValue() != 0) {
                throw RuntimeException("ExifTool failed (exit code: ${process.exitValue()}): ${cause.message}", cause)
            }
            throw cause
        } finally {
            task.cancel(true)
        }
    }

    private inner class Slot(private val idleMillis: Long) {
        private var cached: ExifToolSession? = null
        private var expiry: ScheduledFuture<*>? = null
        private var generation = 0L

        val warm: Boolean @Synchronized get() = cached?.process?.isAlive == true

        @Synchronized
        fun take(reuse: Boolean): ExifToolSession? {
            expiry?.cancel(false)
            expiry = null
            val session = cached ?: return null
            cached = null
            if (reuse && session.process.isAlive) return session
            session.process.stopTool()
            return null
        }

        @Synchronized
        fun park(session: ExifToolSession) {
            val token = ++generation
            cached = session
            expiry = reaper.schedule({
                synchronized(this) {
                    // 被取消的回收任务可能已在等锁，不能关闭再次借出后归还的同一进程。
                    if (token == generation) take(false)
                }
            }, idleMillis, TimeUnit.MILLISECONDS)
        }
    }

    override fun close() {
        reaper.shutdownNow()
        io.shutdownNow()
        primary.take(false)
        spare.take(false)
    }
}

private fun Process.stopTool() {
    if (!isAlive) return
    destroyForcibly()
    try {
        waitFor(1, TimeUnit.SECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}
