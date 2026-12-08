package ch.streckeisen.mycv.backend.cv.generator

import ch.streckeisen.mycv.backend.exceptions.LocalizedException
import ch.streckeisen.mycv.backend.locale.MYCV_KEY_PREFIX
import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.apache.commons.io.FileUtils
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import tools.jackson.core.JacksonException
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory

private val logger = KotlinLogging.logger {}

@Service
class PdfRenderAdmission(
    private val properties: PdfRenderProperties,
    private val accountBudget: PdfRenderAccountBudget,
    meterRegistry: MeterRegistry
) {
    private val slots = Semaphore(properties.maxConcurrentPerReplica)
    private val active = AtomicInteger()
    private val replicaRejections = meterRegistry.counter("mycv.pdf.render.rejected", "reason", "replica")
    private val accountRejections = meterRegistry.counter("mycv.pdf.render.rejected", "reason", "account")
    private val workspaceFailures = meterRegistry.counter("mycv.pdf.render.cleanup.failures", "resource", "workspace")

    init {
        meterRegistry.gauge("mycv.pdf.render.active", active)
    }

    suspend fun render(
        accountId: Long,
        generate: suspend (PdfRenderWorkspace) -> Result<ByteArray>
    ): Result<ByteArray> {
        if (!slots.tryAcquire()) {
            replicaRejections.increment()
            return Result.failure(PdfRenderLimitException(HttpStatus.SERVICE_UNAVAILABLE, null))
        }

        active.incrementAndGet()
        val workspace = PdfRenderWorkspace(properties)
        try {
            val retryAfter = withContext(Dispatchers.IO) { accountBudget.reserve(accountId) }
            if (retryAfter != null) {
                accountRejections.increment()
                return Result.failure(PdfRenderLimitException(HttpStatus.TOO_MANY_REQUESTS, retryAfter))
            }
            return generate(workspace)
        } finally {
            if (workspace.canRelease) {
                try {
                    workspace.delete()
                } catch (_: IOException) {
                    workspace.retain()
                    workspaceFailures.increment()
                    logger.error { "PDF workspace cleanup failed; render slot quarantined" }
                } finally {
                    if (workspace.canRelease) {
                        active.decrementAndGet()
                        slots.release()
                    }
                }
            }
        }
    }
}

class PdfRenderWorkspace(properties: PdfRenderProperties) {
    private var bytesRemaining = properties.maxStagedInputBytes
    private val pictureTimeoutMillis = properties.timeout.toMillis().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    private val temporaryDirectory = lazy { createTempDirectory("mycv-pdf-") }
    val directory: Path by temporaryDirectory
    var canRelease: Boolean = true
        private set

    fun copyPicture(uri: URI, name: String) = writeInput(name) { destination ->
        val connection = uri.toURL().openConnection().apply {
            connectTimeout = pictureTimeoutMillis
            readTimeout = pictureTimeoutMillis
        }
        connection.getInputStream().use { it.copyTo(destination) }
    }

    fun writeInput(name: String, write: (OutputStream) -> Unit) {
        try {
            Files.newOutputStream(directory.resolve(name), CREATE_NEW, WRITE).use { file ->
                write(object : OutputStream() {
                    override fun write(value: Int) {
                        reserveBytes(1)
                        file.write(value)
                    }

                    override fun write(buffer: ByteArray, offset: Int, length: Int) {
                        reserveBytes(length)
                        file.write(buffer, offset, length)
                    }

                    override fun flush() = file.flush()
                })
            }
        } catch (_: IOException) {
            throw LocalizedException("$MYCV_KEY_PREFIX.exceptions.renderInput")
        } catch (_: JacksonException) {
            throw LocalizedException("$MYCV_KEY_PREFIX.exceptions.renderInput")
        }
    }

    private fun reserveBytes(bytes: Int) {
        if (bytes > bytesRemaining) {
            throw IOException("PDF staged input exceeds the workspace budget")
        }
        bytesRemaining -= bytes
    }

    internal fun retain() {
        canRelease = false
    }

    internal fun delete() {
        if (temporaryDirectory.isInitialized()) {
            FileUtils.deleteDirectory(directory.toFile())
        }
    }
}

class PdfRenderLimitException(val status: HttpStatus, val retryAfter: Long?) : RuntimeException()
