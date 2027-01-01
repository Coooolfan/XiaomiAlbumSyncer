package com.coooolfan.xiaomialbumsyncer.utils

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
    private val timeoutMillis: Long = 120_000,
    private val scaleDelayMillis: Long = 500,
    idleMillis: Long = 20_000,
    spareIdleMillis: Long = 3_000,
) : AutoCloseable {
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

    fun run(tool: Path, args: List<String>, failedConditionIsSuccess: Boolean = false): String {
        val slot = acquire()
        try {
            val session = slot.take(tool) ?: openSession(tool)
                ?: return runExifToolOnce(tool, args, failedConditionIsSuccess)
            var parked = false
            try {
                val output = execute(session, args).checkedOutput(failedConditionIsSuccess)
                if (session.process.isAlive) {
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

    private fun openSession(tool: Path): ExifToolSession? {
        val process = ProcessBuilder(tool.toString(), "-stay_open", "True", "-@", "-")
            .redirectErrorStream(true).start()
        val session = ExifToolSession(tool, process)
        // 先用无文件参数的只读命令确认支持状态和请求编号。只有此时尚未提交实际操作，才允许退回单次执行。
        try {
            execute(session, listOf("-ver"), minOf(timeoutMillis, 5_000L)).checkedOutput(false)
            return session
        } catch (e: InterruptedException) {
            process.stopTool()
            throw e
        } catch (_: Exception) {
            process.stopTool()
            return null
        }
    }

    // 只串行分配名额，执行时不持锁。持续排队超过阈值后才启动第二个常驻进程。
    private fun acquire(): Slot {
        admission.lockInterruptibly()
        try {
            val slot = free.takeFirst()
            if (slot === primary || slot.warm) {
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

    private fun execute(session: ExifToolSession, args: List<String>, timeout: Long = timeoutMillis): ExifToolReply {
        // 管道读写都可能阻塞，超时覆盖发送和读取。
        val task = io.submit<ExifToolReply> { session.exchange(args, sequence.incrementAndGet()) }
        try {
            return task.get(timeout, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw RuntimeException("ExifTool timeout", e)
        } catch (e: ExecutionException) {
            // 工具可能在读 stdin 之前退出，优先保留实际退出码。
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
        fun take(tool: Path? = null): ExifToolSession? {
            expiry?.cancel(false)
            expiry = null
            val session = cached ?: return null
            cached = null
            if (session.tool == tool && session.process.isAlive) return session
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
                    if (token == generation) take()
                }
            }, idleMillis, TimeUnit.MILLISECONDS)
        }
    }

    override fun close() {
        reaper.shutdownNow()
        io.shutdownNow()
        primary.take()
        spare.take()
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
