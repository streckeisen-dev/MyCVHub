package ch.streckeisen.mycv.backend.cv.generator.typst

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import ch.streckeisen.mycv.backend.cv.generator.PdfRenderAccountBudget
import ch.streckeisen.mycv.backend.cv.generator.PdfRenderAdmission
import ch.streckeisen.mycv.backend.cv.generator.PdfRenderProperties
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText

@EnabledOnOs(OS.LINUX, OS.MAC)
class TypstServiceTest {
    private val properties = PdfRenderProperties(
        maxConcurrentPerReplica = 1,
        timeout = Duration.ofSeconds(2),
        killGrace = Duration.ofMillis(500),
        maxOutputBytes = 32
    )
    private val metrics = SimpleMeterRegistry()
    private val admission = PdfRenderAdmission(properties, mockk<PdfRenderAccountBudget> {
        every { reserve(any()) } returns null
    }, metrics)

    @Test
    fun `successful render streams PDF bytes and discards noisy diagnostics`() = runBlocking {
        val validOutput = TypstService(properties, metrics) { builder ->
            builder.runFixture("dd if=/dev/zero bs=1024 count=128 >&2; printf '%%PDF-1.7'")
        }
        assertArrayEquals("%PDF-1.7".toByteArray(), compileAndAssertCleanup(validOutput).getOrThrow())
    }

    @Test
    fun `a compiler failure logs category and status without diagnostic content`() = runBlocking {
        val log = LoggerFactory.getLogger(TypstService::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        log.addAppender(appender)
        try {
            val failure = TypstService(properties, metrics) { builder ->
                builder.runFixture("printf 'synthetic-stderr-marker' >&2; exit 3")
            }
            assertTrue(compileAndAssertCleanup(failure).isFailure)
            assertTrue(appender.list.any { it.formattedMessage.contains("category=exit exit=3") })
            assertFalse(appender.list.any { it.formattedMessage.contains("synthetic-stderr-marker") })
        } finally {
            log.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `timeout terminates an unresponsive renderer before releasing its workspace`() = runBlocking {
        val timeoutProperties = properties.copy(timeout = Duration.ofMillis(300))
        lateinit var process: Process
        val renderer = TypstService(timeoutProperties, metrics) { builder ->
            builder.runFixture("trap '' TERM; exec sleep 15").also { process = it }
        }

        assertTrue(compileAndAssertCleanup(renderer).isFailure)
        assertFalse(process.isAlive)
        assertEquals(1.0, metrics.counter("mycv.pdf.render.timeouts").count())
        assertSlotAvailable()
    }

    @Test
    fun `timeout shuts down a renderer with a running child`() = runBlocking {
        val timeoutProperties = properties.copy(timeout = Duration.ofSeconds(1))
        lateinit var childFile: Path
        lateinit var child: ProcessHandle
        val renderer = TypstService(timeoutProperties, metrics) { builder ->
            builder.environment()["FIXTURE_PID_FILE"] = childFile.toString()
            builder.runFixture(
                """
                sleep 15 &
                child=${'$'}!
                printf '%s' "${'$'}child" > "${'$'}FIXTURE_PID_FILE"
                trap 'wait "${'$'}child"; exit 0' TERM
                wait "${'$'}child"
                """.trimIndent()
            )
        }
        val result = admission.render(1) { workspace ->
            childFile = workspace.directory.resolve("fixture.pid")
            val render = async { renderer.compile(workspace, "fixture.typ") }
            withTimeout(700) {
                while (!childFile.exists() || childFile.readText().isEmpty()) {
                    delay(10)
                }
                child = ProcessHandle.of(childFile.readText().toLong()).orElseThrow()
            }
            render.await()
        }

        assertTrue(result.isFailure)
        assertFalse(child.isAlive)
        assertFalse(childFile.exists())
        assertSlotAvailable()
    }

    @Test
    fun `cancellation waits for renderer exit and preserves cancellation`() = runBlocking {
        val started = CompletableDeferred<Process>()
        val renderer = TypstService(properties, metrics) { builder ->
            builder.runFixture("exec sleep 15").also { started.complete(it) }
        }
        lateinit var directory: Path
        val render = async {
            admission.render(1) { workspace ->
                directory = workspace.directory
                renderer.compile(workspace, "fixture.typ")
            }
        }
        val process = started.await()
        render.cancelAndJoin()

        assertTrue(render.isCancelled)
        assertFalse(process.isAlive)
        assertFalse(directory.exists())
        assertSlotAvailable()
    }

    @Test
    fun `oversized PDF output fails and the renderer is stopped`() = runBlocking {
        lateinit var process: Process
        val renderer = TypstService(properties, metrics) { builder ->
            builder.runFixture("printf '%050d' 0; exec sleep 15").also { process = it }
        }
        val error = compileAndAssertCleanup(renderer).exceptionOrNull()
        assertEquals("PDF rendering failed: output_limit", error?.message)
        assertFalse(process.isAlive)
        assertSlotAvailable()
    }

    @Test
    fun `process startup failure cleans up the workspace and frees admission`() = runBlocking {
        val renderer = TypstService(properties, metrics) { throw IOException("fixture start failure") }
        assertTrue(compileAndAssertCleanup(renderer).isFailure)
        assertSlotAvailable()
    }

    private suspend fun compileAndAssertCleanup(renderer: TypstService): Result<ByteArray> {
        lateinit var directory: Path
        val result = admission.render(1) { workspace ->
            directory = workspace.directory
            renderer.compile(workspace, "fixture.typ")
        }
        assertFalse(directory.exists())
        return result
    }

    private suspend fun assertSlotAvailable() {
        val renderer = TypstService(properties, metrics) { it.runFixture("printf '%%PDF-1.7'") }
        assertTrue(compileAndAssertCleanup(renderer).isSuccess)
        assertEquals(0.0, metrics.get("mycv.pdf.render.active").gauge().value())
    }

    private fun ProcessBuilder.runFixture(script: String): Process = command("sh", "-c", script).start()
}
