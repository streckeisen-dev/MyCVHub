package ch.streckeisen.mycv.backend.cv.generator

import ch.streckeisen.mycv.backend.exceptions.LocalizedException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import java.nio.file.Path
import kotlin.io.path.exists

class PdfRenderAdmissionTest {
    @Test
    fun `replica rejects excess requests before consuming account budget`() = runBlocking {
        val budget = mockk<PdfRenderAccountBudget> { every { reserve(any()) } returns null }
        val admission = PdfRenderAdmission(
            PdfRenderProperties(maxConcurrentPerReplica = 1), budget, SimpleMeterRegistry()
        )
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val firstRender = async {
            admission.render(1) {
                entered.complete(Unit)
                finish.await()
                Result.success(byteArrayOf())
            }
        }
        entered.await()
        try {
            val error = assertInstanceOf(
                PdfRenderLimitException::class.java,
                admission.render(2) { error("render must not start") }.exceptionOrNull()
            )
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.status)
            verify(exactly = 0) { budget.reserve(2) }
        } finally {
            finish.complete(Unit)
        }
        assertTrue(firstRender.await().isSuccess)
    }

    @Test
    fun `account limit includes retry time and immediately releases replica capacity`() = runBlocking {
        val budget = mockk<PdfRenderAccountBudget> {
            every { reserve(1) } returns 20
            every { reserve(2) } returns null
        }
        val admission = PdfRenderAdmission(
            PdfRenderProperties(maxConcurrentPerReplica = 1), budget, SimpleMeterRegistry()
        )
        val error = assertInstanceOf(
            PdfRenderLimitException::class.java,
            admission.render(1) { error("render must not start") }.exceptionOrNull()
        )

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, error.status)
        assertEquals(20L, error.retryAfter)
        assertTrue(admission.render(2) { Result.success(byteArrayOf()) }.isSuccess)
    }

    @Test
    fun `each workspace has one cumulative budget for staged input files`() = runBlocking {
        val budget = mockk<PdfRenderAccountBudget> { every { reserve(any()) } returns null }
        val admission = PdfRenderAdmission(
            PdfRenderProperties(maxStagedInputBytes = 8), budget, SimpleMeterRegistry()
        )
        lateinit var directory: Path

        val result = runCatching {
            admission.render(1) { workspace ->
                directory = workspace.directory
                workspace.writeInput("profile.jpg") { it.write(ByteArray(5)) }
                workspace.writeInput("input.json") { it.write(ByteArray(4)) }
                Result.success(byteArrayOf())
            }
        }

        assertInstanceOf(LocalizedException::class.java, result.exceptionOrNull())
        assertFalse(directory.exists())
    }
}
