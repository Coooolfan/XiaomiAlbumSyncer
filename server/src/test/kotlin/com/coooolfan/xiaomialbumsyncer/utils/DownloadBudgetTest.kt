package com.coooolfan.xiaomialbumsyncer.utils

import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DownloadBudgetTest {
    @Test fun growsWhenFasterRetreatsOnPlateauOrPressureAndNeverCancelsWrites() = runBlocking {
        val clock = AtomicLong()
        val pressure = AtomicBoolean()
        val budget = DownloadBudget(true, 1, SharedDownloads(), clock::get, pressure::get)
        val progress = DownloadProgress(budget, clock::get)
        suspend fun wave(bytes: Int) = coroutineScope {
            val size = budget.limit
            val started = CountDownLatch(size)
            val release = CountDownLatch(1)
            val work = List(size) {
                async(Dispatchers.IO) {
                    progress.transfer {
                        progress.written(bytes)
                        started.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
            }
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS))
                assertEquals(size, progress.snapshot().activeDownloads)
                clock.addAndGet(500_000_000)
            } finally {
                release.countDown()
            }
            work.awaitAll()
            assertEquals(0, progress.snapshot().activeDownloads)
        }
        assertEquals(16, budget.limit)
        wave(100)
        assertEquals(20, budget.limit)
        wave(100)
        assertEquals(24, budget.limit)
        wave(84)
        assertEquals(20, budget.limit)
        pressure.set(true)
        repeat(5) { wave(100) }
        assertEquals(4, budget.limit)
        pressure.set(false)
        repeat(12) { wave(100) }
        assertEquals(32, budget.limit)
        assertThrows(IOException::class.java) {
            runBlocking { progress.transfer { throw IOException("network") } }
        }
        assertEquals(16, budget.limit)
        wave(100)
    }

    @Test fun sharedPermitsAreFairAndReturnedAfterCancellationAndFailure() = runBlocking {
        val shared = SharedDownloads(maximum = 3, autoMaximum = 2)
        val auto = List(2) { DownloadProgress(DownloadBudget(true, 8, shared)) }
        val manual = DownloadProgress(DownloadBudget(false, 50, shared))
        val entered = CountDownLatch(3)
        val release = CountDownLatch(1)
        val completed = AtomicInteger()
        val jobs = (auto + manual).map { progress ->
            launch(Dispatchers.IO) {
                progress.transfer {
                    entered.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                    completed.incrementAndGet()
                }
            }
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertEquals(1, manual.snapshot().activeDownloads)
            val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
                auto.first().transfer { fail<Unit>("cancelled waiter started") }
            }
            cancelled.cancelAndJoin()
            assertTrue(cancelled.isCancelled)
            val next = launch(start = CoroutineStart.UNDISPATCHED) {
                manual.transfer { completed.incrementAndGet() }
            }
            assertFalse(next.isCompleted)
            release.countDown()
            next.join()
        } finally {
            release.countDown()
        }
        jobs.joinAll()
        assertEquals(4, completed.get())
        for (run in auto + manual) {
            assertThrows(IOException::class.java) { runBlocking { run.transfer { throw IOException() } } }
            withTimeout(3000) { run.transfer { run.written(7) } }
            assertEquals(7L, run.snapshot().downloadedBytes)
            assertEquals(0, run.snapshot().activeDownloads)
        }
        assertEquals(50, manual.budget.limit)
    }
}
