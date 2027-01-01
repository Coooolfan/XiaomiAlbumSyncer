package com.coooolfan.xiaomialbumsyncer.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ExifToolRunnerTest {
    @TempDir lateinit var root: Path
    private val tool get() = root.resolve("exif/exiftool")
    private val log get() = root.resolve("exif/requests")
    private val environment get() = mapOf(
        "APP_PLATFORM" to "ugos",
        "UGAPP_INSTALL_DIR" to root.toString(),
        "PATH" to "${tool.parent}:/usr/bin",
    )

    @BeforeEach
    fun installTool() {
        Files.createDirectories(tool.parent)
        Files.writeString(tool, FAKE_TOOL)
        check(tool.toFile().setExecutable(true))
    }

    @Test
    fun `default and absolute paths share a worker and isolate JSON and conditional writes`() {
        ExifToolRunner(environment).use { runner ->
            val first = runner.run(Path.of("exiftool"), listOf("pid"))
            assertEquals("[{\n  \"SourceFile\": \"中文 空格.mp4\"\n}]", runner.run(tool, listOf("-j", "-G", "中文 空格.mp4")))
            assertEquals("1 files failed condition", runner.run(tool, listOf("skip"), failedConditionIsSuccess = true))
            assertEquals(first, runner.run(tool, listOf("pid")))
            assertEquals(4, Files.readAllLines(log).map { it.substringAfter(' ') }.distinct().size)
            assertThrows(RuntimeException::class.java) { runner.run(tool, listOf("skip")) }
            assertThrows(RuntimeException::class.java) { runner.run(tool, listOf("failed"), failedConditionIsSuccess = true) }
        }
    }

    @Test
    fun `only bundled UGOS commands with lossless line arguments may persist`() {
        for (env in listOf(environment + ("APP_PLATFORM" to "fnos"), environment + ("UGAPP_INSTALL_DIR" to "relative"))) {
            ExifToolRunner(env).use { assertEquals("once:pid", it.run(tool, listOf("pid"))) }
        }
        val external = Files.copy(tool, root.resolve("custom"))
        ExifToolRunner(environment).use { runner ->
            assertEquals("once:pid", runner.run(external, listOf("pid")))
            for (arg in listOf("a\n-execute4", "a\rb", "#file", " leading", "", "-execute7", "-stay_open", "-@")) {
                // runExifTool normalizes output line endings, including CR, as before.
                assertEquals("once:${arg.replace('\r', '\n')}", runner.run(Path.of("exiftool"), listOf(arg)))
            }
        }
    }

    @Test
    fun `unexpected exit protocol faults and timeout discard the worker without replaying the request`() {
        ExifToolRunner(environment, timeoutMillis = 500).use { runner ->
            var pid = runner.run(tool, listOf("pid"))
            for (arg in listOf("crash", "wrong-id", "no-status", "hang")) {
                val error = assertThrows(RuntimeException::class.java) { runner.run(tool, listOf(arg)) }
                if (arg == "crash") assertTrue(error.message!!.startsWith("ExifTool failed (exit code: 126)"))
                if (arg == "hang") assertEquals("ExifTool timeout", error.message)
                assertEquals(2, Files.readAllLines(log).count { it.startsWith("$pid ") })
                assertTrue(!alive(pid))
                pid = runner.run(tool, listOf("pid"))
            }
            assertEquals(9, Files.readAllLines(log).size)
        }
    }

    @Test
    fun `launcher exiting before reading a request retains the real exit code`() {
        Files.writeString(tool, "#!/bin/sh\necho 'exiftool: loader missing' >&2\nexit 126\n")
        ExifToolRunner(environment).use { runner ->
            val error = assertThrows(RuntimeException::class.java) { runner.run(tool, listOf("pid")) }
            assertTrue(error.message!!.startsWith("ExifTool failed (exit code: 126)"))
        }
    }

    @Test
    fun `interruption releases the busy worker for the next caller`() {
        ExifToolRunner(environment, timeoutMillis = 5_000).use { runner ->
            val task = FutureTask { runCatching { runner.run(tool, listOf("hang")) }.exceptionOrNull() }
            val caller = thread { task.run() }
            await { Files.exists(log) && Files.size(log) > 0 }
            caller.interrupt()
            assertTrue(task.get(2, TimeUnit.SECONDS) is InterruptedException)
            val pid = Files.readAllLines(log).single().substringBefore(' ')
            assertTrue(!alive(pid))
            assertTrue(alive(runner.run(tool, listOf("pid"))))
        }
    }

    @Test
    fun `a brief burst stays on one worker and a one-shot call evicts a warm spare`() {
        Executors.newFixedThreadPool(2).use { pool ->
            val results = listOf(2_000L to 1, 0L to 2)
            for ((delay, expectedWorkers) in results) {
                Files.writeString(log, "")
                ExifToolRunner(environment, scaleDelayMillis = delay).use { runner ->
                    val primary = runner.run(tool, listOf("pid"))
                    pool.invokeAll((1..2).map { Callable { runner.run(tool, listOf("slow-$it")) } }).forEach { it.get() }
                    val pids = Files.readAllLines(log).map { it.substringBefore(' ') }.toSet()
                    assertEquals(expectedWorkers, pids.size)
                    assertEquals("once:#file", runner.run(tool, listOf("#file")))
                    assertEquals(setOf(primary), pids.filter(::alive).toSet())
                }
            }
        }
    }

    @Test
    fun `sustained demand starts at most two workers then retires the spare first`() {
        ExifToolRunner(environment, scaleDelayMillis = 60, spareIdleMillis = 250, idleMillis = 1_000).use { runner ->
            val primary = runner.run(tool, listOf("pid"))
            Executors.newFixedThreadPool(6).use { pool ->
                val calls = (1..12).map { Callable { runner.run(tool, listOf("slow-$it")) } }
                val results = pool.invokeAll(calls).map { it.get() }
                assertEquals((1..12).map { "slow-$it" }, results)
            }
            val pids = Files.readAllLines(log).map { it.substringBefore(' ') }.toSet()
            assertEquals(2, pids.size)
            await { pids.count(::alive) == 1 }
            assertTrue(alive(primary))
            await { !alive(primary) }
        }
    }

    private fun alive(pid: String) = ProcessHandle.of(pid.toLong()).map { it.isAlive }.orElse(false)

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for ExifTool process state" }
            Thread.sleep(10)
        }
    }

    companion object {
        // Implement only the framing needed by the tests, without a system ExifTool dependency.
        private val FAKE_TOOL = $$"""
            #!/bin/sh
            if [ "$*" != '-stay_open True -@ -' ]; then
                printf 'once:%s\n' "$1"
                exit 0
            fi
            cd "${0%/*}" || exit 1
            while IFS= read -r line; do
                case "$line" in
                    -stay_open) exit 0 ;;
                    -echo3) IFS= read -r marker ;;
                    -execute*)
                        id=${line#-execute}
                        printf '%s %s\n' "$$" "$id" >> requests
                        [ "$marker" = "XAS-status-$id:"'${status}' ] || exit 111
                        status=0
                        case "$arg" in
                            pid) echo "$$" ;;
                            *.mp4) printf '[{\n  "SourceFile": "%s"\n}]\n' "$arg" ;;
                            skip) echo '1 files failed condition' >&2; status=2 ;;
                            failed) echo 'write failed' >&2; status=2 ;;
                            crash) exit 126 ;;
                            wrong-id) id=0 ;;
                            no-status) echo "{ready$id}"; continue ;;
                            hang) exec /bin/sleep 10 ;;
                            slow-*) /bin/sleep 0.05; echo "$arg" ;;
                        esac
                        printf 'XAS-status-%s:%s\n{ready%s}\n' "$id" "$status" "$id"
                        ;;
                    *) arg=$line ;;
                esac
            done
        """.trimIndent()
    }
}
