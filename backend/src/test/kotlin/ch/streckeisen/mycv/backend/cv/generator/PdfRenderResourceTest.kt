package ch.streckeisen.mycv.backend.cv.generator

import ch.streckeisen.mycv.backend.ControllerAdvice
import ch.streckeisen.mycv.backend.account.AccountStatus
import ch.streckeisen.mycv.backend.account.ApplicantAccountService
import ch.streckeisen.mycv.backend.coverletter.CoverLetterGenerationResource
import ch.streckeisen.mycv.backend.coverletter.CoverLetterGenerationService
import ch.streckeisen.mycv.backend.coverletter.CoverLetterGenerationSnapshot
import ch.streckeisen.mycv.backend.coverletter.CoverLetterGenerationValidationService
import ch.streckeisen.mycv.backend.cv.generator.data.CVDataService
import ch.streckeisen.mycv.backend.cv.generator.typst.TypstService
import ch.streckeisen.mycv.backend.cv.profile.ProfileService
import ch.streckeisen.mycv.backend.cv.profile.picture.ProfilePicture
import ch.streckeisen.mycv.backend.cv.profile.picture.ProfilePictureService
import ch.streckeisen.mycv.backend.locale.MessagesService
import ch.streckeisen.mycv.backend.security.MyCvPrincipal
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.ObjectMapper
import java.io.IOException
import java.nio.file.Path
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.writeText

class PdfRenderResourceTest {
    @Test
    fun `both endpoints return PDFs and share an account limit`() {
        assumeTrue(typstInstalled(), "Typst is required for the PDF response fixture")
        val principal = MyCvPrincipal("fixture", 1, AccountStatus.VERIFIED, null)
        val messages = mockk<MessagesService>(relaxed = true)
        val properties = PdfRenderProperties()
        val metrics = SimpleMeterRegistry()
        val requests = AtomicInteger()
        val budget = mockk<PdfRenderAccountBudget> {
            every { reserve(principal.id) } answers { if (requests.incrementAndGet() > 2) 30L else null }
        }
        val admission = PdfRenderAdmission(properties, budget, metrics)
        val typst = TypstService(properties, metrics) { builder ->
            // Use a self-contained template so the fixture needs no external package downloads.
            Path.of(builder.command()[4]).writeText("Synthetic document")
            builder.start()
        }

        val pictures = mockk<ProfilePictureService> {
            every { getCVPicture(principal.id, principal.id, any()) } returns Result.success(
                ProfilePicture("profile.png", javaClass.classLoader.getResource("profile.png")!!.toURI())
            )
        }
        val cv = CVGeneratorResource(
            CVGeneratorService(
                mockk<CvGeneratorValidationService> {
                    every { validateProfileCompleteness(any()) } returns Result.success(Unit)
                    every { validateConfiguration(any(), any()) } returns Result.success(Unit)
                },
                mockk<ProfileService> {
                    every { findByAccountIdForCVGeneration(principal.id) } returns Result.success(
                        CVGenerationSnapshot(
                            1, true, "Test", "Applicant", "test@example.org", "11111111",
                            "Test Street", null, "8000", "Test City", LocalDate.of(1990, 1, 1), "en",
                            "profile.png", "Developer", null, emptyList(), emptyList(), emptyList(), emptyList()
                        )
                    )
                },
                pictures, ObjectMapper(), typst, CVDataService(messages), admission
            ), messages
        )

        val coverLetter = CoverLetterGenerationResource(
            CoverLetterGenerationService(
                mockk<CoverLetterGenerationValidationService> {
                    every { validateGenerationRequest(any()) } returns Result.success(Unit)
                },
                mockk<ApplicantAccountService> {
                    every { findByIdForCoverLetterGeneration(principal.id) } returns Result.success(
                        CoverLetterGenerationSnapshot(
                            1, true, "Test", "Applicant", "test@example.org", "11111111",
                            "Test Street", null, "8000", "Test City", "profile.png", "Developer"
                        )
                    )
                },
                pictures, ObjectMapper(), typst, admission
            ), messages
        )

        val mvc = MockMvcBuilders.standaloneSetup(cv, coverLetter)
            .setControllerAdvice(ControllerAdvice(messages))
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
        val cvJson = """{"cvStyle":"modern"}"""
        val coverLetterJson = """
            {"style":"modern","language":"en","application":{"jobTitle":"Developer","company":"Test Company",
             "addressee":"Hiring team","salutation":"Hello","companyAddress":{"street":"Test Street",
             "postcode":"8000","city":"Test City"},"content":"Synthetic letter.","closing":"Regards"}}
        """.trimIndent()

        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(principal, null)
        try {
            fun render(path: String, body: String) = mvc.perform(
                post(path).contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_PDF).content(body)
            ).andExpect(request().asyncStarted()).andReturn()

            for ((path, body) in listOf("/api/cv/generate" to cvJson, "/api/cover-letter/generate" to coverLetterJson)) {
                val pdf = mvc.perform(asyncDispatch(render(path, body)))
                    .andExpect(status().isOk)
                    .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                    .andReturn().response.contentAsByteArray
                assertTrue(pdf.decodeToString(endIndex = 5) == "%PDF-")
            }

            mvc.perform(asyncDispatch(render("/api/cv/generate", cvJson)))
                .andExpect(status().isTooManyRequests)
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "30"))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    private fun typstInstalled(): Boolean = try {
        ProcessBuilder("typst", "--version")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .waitFor() == 0
    } catch (_: IOException) {
        false
    }
}
