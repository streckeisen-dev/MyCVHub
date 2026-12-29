package ch.streckeisen.mycv.backend.cv.generator.typst

import ch.streckeisen.mycv.backend.cv.generator.PdfRenderProperties
import ch.streckeisen.mycv.backend.cv.generator.PdfRenderWorkspace
import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}
private const val PROCESS_POLL_MILLIS = 10L

@Service
class TypstService internal constructor(
    private val properties: PdfRenderProperties,
    meterRegistry: MeterRegistry,
    private val startProcess: (ProcessBuilder) -> Process
) {
    @Autowired
    constructor(properties: PdfRenderProperties, meterRegistry: MeterRegistry) :
        this(properties, meterRegistry, ProcessBuilder::start)

    private val timeouts = meterRegistry.counter("mycv.pdf.render.timeouts")
    private val cleanupFailures = meterRegistry.counter("mycv.pdf.render.cleanup.failures", "resource", "process")

    suspend fun compile(workspace: PdfRenderWorkspace, sourceFile: String): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            val startedAt = TimeSource.Monotonic.markNow()
            val sourcePath = workspace.directory.resolve(sourceFile)
            // Keep the generated PDF off disk. The stdout reader enforces the in-memory limit.
            // Discard stderr at the OS level so diagnostics cannot block Typst or enter app logs.
            val process = try {
                startProcess(
                    ProcessBuilder("typst", "compile", "--format", "pdf", sourcePath.toString(), "-")
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                )
            } catch (_: IOException) {
                return@withContext failed("start", startedAt)
            }

            val root = process.toHandle()
            val children = RendererChildren(root)
            try {
                process.outputStream.close()
                val output = readOutput(process.inputStream)
                return@withContext awaitResult(process, children, output, startedAt)
            } catch (_: PdfOutputLimitExceeded) {
                return@withContext failed("output_limit", startedAt)
            } catch (_: IOException) {
                return@withContext failed("output_io", startedAt)
            } finally {
                withContext(NonCancellable) {
                    cleanUp(workspace, root, children)
                }
            }
        }

    private suspend fun awaitResult(
        process: Process,
        children: RendererChildren,
        output: CompletableFuture<ByteArray>,
        startedAt: TimeSource.Monotonic.ValueTimeMark
    ): Result<ByteArray> {
        val result = withTimeoutOrNull(properties.timeout.toMillis()) {
            while (process.isAlive || !output.isDone) {
                children.refresh()
                if (output.isCompletedExceptionally) {
                    output.await()
                }
                delay(PROCESS_POLL_MILLIS)
            }
            val exitCode = process.exitValue()
            if (exitCode == 0) {
                Result.success(output.await())
            } else {
                failed("exit", startedAt, exitCode)
            }
        }
        if (result != null) {
            return result
        }
        timeouts.increment()
        return failed("timeout", startedAt)
    }

    private suspend fun cleanUp(workspace: PdfRenderWorkspace, root: ProcessHandle, children: RendererChildren) {
        val exited = try {
            stop(root, children)
        } catch (_: RuntimeException) {
            false
        }
        if (!exited) {
            workspace.retain()
            cleanupFailures.increment()
            logger.error { "PDF renderer exit unconfirmed; render slot quarantined" }
        }
    }

    private fun readOutput(input: InputStream): CompletableFuture<ByteArray> {
        val output = CompletableFuture<ByteArray>()
        Thread.startVirtualThread {
            try {
                output.complete(input.use { readBounded(it) })
            } catch (ex: Throwable) {
                output.completeExceptionally(ex)
            }
        }
        return output
    }

    private fun readBounded(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream(minOf(DEFAULT_BUFFER_SIZE, properties.maxOutputBytes))
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer, 0, minOf(buffer.size, properties.maxOutputBytes - output.size() + 1))
            if (count < 0) {
                return output.toByteArray()
            }
            if (count > properties.maxOutputBytes - output.size()) {
                throw PdfOutputLimitExceeded()
            }
            output.write(buffer, 0, count)
        }
    }

    private suspend fun stop(root: ProcessHandle, children: RendererChildren): Boolean {
        children.refresh()
        if (!root.isAlive && children.live.isEmpty()) {
            return true
        }
        (children.live + root).filter(ProcessHandle::isAlive).forEach { process ->
            runCatching { process.destroy() }
        }
        if (awaitExit(root, children)) {
            return children.inspected
        }

        (children.live + root).filter(ProcessHandle::isAlive).forEach { process ->
            runCatching { process.destroyForcibly() }
        }
        return awaitExit(root, children) && children.inspected
    }

    private suspend fun awaitExit(root: ProcessHandle, children: RendererChildren): Boolean =
        withTimeoutOrNull(properties.killGrace.toMillis()) {
            while (root.isAlive || children.live.isNotEmpty()) {
                children.refresh()
                delay(PROCESS_POLL_MILLIS)
            }
            true
        } ?: false

    private class RendererChildren(private val root: ProcessHandle) {
        private val observed = mutableSetOf<ProcessHandle>()
        var inspected = true
            private set
        val live: List<ProcessHandle>
            get() = observed.filter(ProcessHandle::isAlive)

        fun refresh() {
            if (root.isAlive && inspected) {
                try {
                    root.descendants().use { it.forEach(observed::add) }
                } catch (_: RuntimeException) {
                    // Some sandboxes forbid process enumeration. The root can still be terminated.
                    inspected = false
                }
            }
        }
    }

    private fun failed(
        category: String,
        startedAt: TimeSource.Monotonic.ValueTimeMark,
        exitCode: Int? = null
    ): Result<ByteArray> {
        logger.warn { "PDF renderer failed: category=$category exit=$exitCode elapsedMs=${startedAt.elapsedNow().inWholeMilliseconds}" }
        return Result.failure(TypstException("PDF rendering failed: $category"))
    }

    private class PdfOutputLimitExceeded : IOException()
}
