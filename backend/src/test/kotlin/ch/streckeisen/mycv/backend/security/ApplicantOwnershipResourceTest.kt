package ch.streckeisen.mycv.backend.security

import ch.streckeisen.mycv.backend.account.AccountDetailsEntity
import ch.streckeisen.mycv.backend.account.ApplicantAccountEntity
import ch.streckeisen.mycv.backend.account.ApplicantAccountRepository
import ch.streckeisen.mycv.backend.account.auth.ACCESS_TOKEN_NAME
import ch.streckeisen.mycv.backend.account.auth.AuthTokenService
import ch.streckeisen.mycv.backend.application.ApplicationEntity
import ch.streckeisen.mycv.backend.application.ApplicationRepository
import ch.streckeisen.mycv.backend.application.ApplicationStatus
import ch.streckeisen.mycv.backend.application.ApplicationTransition
import ch.streckeisen.mycv.backend.application.dto.ApplicationTransitionRequestDto
import ch.streckeisen.mycv.backend.application.dto.ApplicationUpdateDto
import ch.streckeisen.mycv.backend.application.dto.ScheduledWorkExperienceDto
import ch.streckeisen.mycv.backend.applicationTemplate.dto.ApplicationTemplateUpdateDto
import ch.streckeisen.mycv.backend.applicationTemplate.dto.CoverLetterConfigurationUpdateDto
import ch.streckeisen.mycv.backend.coverletter.CoverLetterStyle
import ch.streckeisen.mycv.backend.cv.experience.WorkExperienceRepository
import ch.streckeisen.mycv.backend.cv.generator.CVStyle
import ch.streckeisen.mycv.backend.cv.generator.CvConfigurationRequestDto
import ch.streckeisen.mycv.backend.cv.generator.IncludedCvContentDto
import ch.streckeisen.mycv.backend.cv.profile.ProfileEntity
import ch.streckeisen.mycv.backend.cv.profile.ProfileRepository
import ch.streckeisen.mycv.backend.cv.profile.picture.ProfilePicture
import ch.streckeisen.mycv.backend.cv.profile.picture.ProfilePictureService
import ch.streckeisen.mycv.backend.cv.skill.SkillEntity
import ch.streckeisen.mycv.backend.cv.skill.SkillRepository
import ch.streckeisen.mycv.backend.scheduled.data.AddWorkExperienceEntryTaskData
import com.github.kagkarlsson.scheduler.Scheduler
import com.github.kagkarlsson.scheduler.task.SchedulableInstance
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import jakarta.persistence.EntityManager
import jakarta.servlet.Filter
import jakarta.servlet.http.Cookie
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.jdbc.EmbeddedDatabaseConnection
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockPart
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.time.LocalDate
import java.time.LocalDateTime

@SpringBootTest(properties = ["db-scheduler.enabled=false"])
@ActiveProfiles("test")
@AutoConfigureTestDatabase(connection = EmbeddedDatabaseConnection.H2)
@Transactional
class ApplicantOwnershipResourceTest {
    @Autowired private lateinit var webContext: WebApplicationContext
    @Autowired @Qualifier("springSecurityFilterChain") private lateinit var securityFilter: Filter
    @Autowired private lateinit var accounts: ApplicantAccountRepository
    @Autowired private lateinit var profiles: ProfileRepository
    @Autowired private lateinit var applications: ApplicationRepository
    @Autowired private lateinit var skills: SkillRepository
    @Autowired private lateinit var workExperiences: WorkExperienceRepository
    @Autowired private lateinit var authTokens: AuthTokenService
    @Autowired private lateinit var json: ObjectMapper
    @Autowired private lateinit var entityManager: EntityManager
    @Autowired private lateinit var scheduler: Scheduler
    @Autowired private lateinit var addScheduledWorkExperienceTask: OneTimeTask<AddWorkExperienceEntryTaskData>

    private lateinit var mvc: MockMvc
    private lateinit var owner: Applicant
    private lateinit var other: Applicant

    @BeforeEach
    fun setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(webContext)
            .addFilters<DefaultMockMvcBuilder>(securityFilter)
            .build()
        clearMocks(scheduler, answers = false)
        owner = applicant("owner")
        other = applicant("other")
    }

    @Test
    fun applicationReadsAndWritesStayWithTheOwner() {
        val owned = application(owner)
        val unrelated = application(other)

        mvc.perform(get("/api/application/{id}", owned).cookie(other.cookie))
            .andExpect(status().isBadRequest)
        mvc.perform(get("/api/application/search").param("page", "0").cookie(other.cookie))
            .andExpect(status().isOk)
            .andExpect(content().string(not(containsString("owner application"))))
            .andExpect(content().string(containsString("other application")))

        val update = ApplicationUpdateDto(owned, "Updated job", "Example AG", null, null)
        mvc.perform(post("/api/application").cookie(other.cookie)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(update)))
            .andExpect(status().isBadRequest)
        mvc.perform(put("/api/application/{id}/archive", owned).cookie(other.cookie))
            .andExpect(status().isBadRequest)
        mvc.perform(delete("/api/application/{id}", owned).cookie(other.cookie))
            .andExpect(status().isBadRequest)

        flushAndClear()
        mvc.perform(get("/api/application/{id}", owned).cookie(owner.cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.jobTitle").value("owner application"))
            .andExpect(jsonPath("$.isArchived").value(false))
        mvc.perform(post("/api/application").cookie(owner.cookie)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(update)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.jobTitle").value("Updated job"))
        mvc.perform(get("/api/application/{id}", unrelated).cookie(other.cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.jobTitle").value("other application"))
    }

    @Test
    fun templatesRejectForeignTemplateIdsAndForeignCvEntries() {
        val ownedSkill = skill(owner)
        val unrelatedSkill = skill(other)
        val ownedTemplate = saveTemplate(owner, template("Owner template", ownedSkill))
            .andExpect(status().isOk)
            .andReturn().response.contentAsString
        val templateId = json.readTree(ownedTemplate).path("id").asLong()

        mvc.perform(get("/api/application-template/{id}", templateId).cookie(other.cookie))
            .andExpect(status().isBadRequest)
        mvc.perform(get("/api/application-template").cookie(other.cookie))
            .andExpect(status().isOk)
            .andExpect(content().json("[]"))
        saveTemplate(other, template("Attempted edit", unrelatedSkill, templateId))
            .andExpect(status().isBadRequest)
        mvc.perform(delete("/api/application-template/{id}", templateId).cookie(other.cookie))
            .andExpect(status().isBadRequest)

        saveTemplate(other, template("Other template", ownedSkill))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors.includedSkills").exists())
        saveTemplate(other, template("Other template", unrelatedSkill))
            .andExpect(status().isOk)
        mvc.perform(get("/api/application-template/{id}", templateId).cookie(owner.cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.name").value("Owner template"))
    }

    @Test
    fun scheduledWorkExperienceIsEnqueuedAndWrittenOnlyForTheApplicationOwner() {
        val owned = application(owner, ApplicationStatus.OFFER_RECEIVED)
        flushAndClear()
        val transition = ApplicationTransitionRequestDto(
            owned, "Accepted offer",
            ScheduledWorkExperienceDto("Engineer", "Zurich", "Example AG", LocalDate.now().plusDays(7), "New role")
        )

        mvc.perform(acceptOffer(other, transition)).andExpect(status().isBadRequest)
        verify(exactly = 0) { scheduler.schedule(any<SchedulableInstance<AddWorkExperienceEntryTaskData>>()) }
        mvc.perform(acceptOffer(owner, transition)).andExpect(status().isOk)

        val scheduled = slot<SchedulableInstance<AddWorkExperienceEntryTaskData>>()
        verify(exactly = 1) { scheduler.schedule(capture(scheduled)) }
        assertEquals(owner.accountId, scheduled.captured.taskInstance.data.accountId)
        addScheduledWorkExperienceTask.executeOnce(scheduled.captured.taskInstance, mockk())
        flushAndClear()

        val entry = workExperiences.findAll().single()
        assertEquals(owner.profileId, entry.profile.id)
        assertEquals("Engineer", entry.jobTitle)
    }

    @Test
    fun withdrawingAProfileBlocksOtherViewersAndOwnerPreviewIsNotCacheable() {
        val url = "/api/public/profile/{username}"
        mvc.perform(get(url, owner.username))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.jobTitle").value("Engineer"))
            .andExpect(jsonPath("$.email").doesNotExist())
            .andExpect(jsonPath("$.phone").doesNotExist())
            .andExpect(jsonPath("$.address").doesNotExist())

        val withdrawal = """{"jobTitle":"Engineer","isProfilePublic":false}"""
        val data = MockPart("data", withdrawal.toByteArray())
        data.headers.contentType = MediaType.APPLICATION_JSON
        mvc.perform(multipart("/api/profile").part(data).cookie(owner.cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.isProfilePublic").value(false))
        flushAndClear()
        mvc.perform(get(url, owner.username)).andExpect(status().isBadRequest)
        mvc.perform(get(url, owner.username).cookie(other.cookie)).andExpect(status().isBadRequest)
        mvc.perform(get(url, owner.username).cookie(owner.cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.jobTitle").value("Engineer"))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
    }

    private fun applicant(name: String): Applicant {
        val username = "$name@example.test"
        val account = accounts.save(
            ApplicantAccountEntity(
                username = username, password = "fixture-password", isOAuthUser = false, isVerified = true,
                accountDetails = AccountDetailsEntity(
                    firstName = name, lastName = "Applicant", email = username, phone = "+41790000000",
                    birthday = LocalDate.of(1990, 1, 1), street = "Main Street", houseNumber = "1",
                    postcode = "8000", city = "Zurich", country = "CH", language = "en"
                )
            )
        )
        val profile = profiles.save(
            ProfileEntity(
                jobTitle = "Engineer", bio = null, isProfilePublic = true, isEmailPublic = false,
                isPhonePublic = false, isAddressPublic = false, hideDescriptions = false,
                profilePicture = "fixture-picture", account = account
            )
        )
        flushAndClear()
        val token = authTokens.generateAuthData(username).getOrThrow().accessToken
        return Applicant(username, account.id!!, profile.id!!, Cookie(ACCESS_TOKEN_NAME, token))
    }

    private fun application(applicant: Applicant, status: ApplicationStatus = ApplicationStatus.UNSENT): Long =
        applications.save(
            ApplicationEntity(
                jobTitle = "${applicant.username.substringBefore('@')} application",
                company = "Example AG", status = status, createdAt = LocalDateTime.now(),
                account = accounts.findById(applicant.accountId).orElseThrow()
            )
        ).id!!

    private fun skill(applicant: Applicant): Long {
        val id = skills.save(
            SkillEntity(name = "Kotlin", type = "Technical", level = 3,
                profile = profiles.findById(applicant.profileId).orElseThrow())
        ).id!!
        flushAndClear()
        return id
    }

    private fun template(name: String, skillId: Long, id: Long? = null) = ApplicationTemplateUpdateDto(
        id, name,
        CvConfigurationRequestDto(CVStyle.MODERN.styleKey, IncludedCvContentDto(emptyList(), emptyList(), emptyList(), listOf(skillId)), null),
        CoverLetterConfigurationUpdateDto(
            CoverLetterStyle.MODERN.styleKey, "en", false, "Application text", "Kind regards", null
        )
    )

    private fun saveTemplate(applicant: Applicant, template: ApplicationTemplateUpdateDto) =
        mvc.perform(post("/api/application-template").cookie(applicant.cookie)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(template)))

    private fun acceptOffer(applicant: Applicant, transition: ApplicationTransitionRequestDto) =
        put("/api/application/transition/{id}", ApplicationTransition.OFFER_ACCEPTED.id).cookie(applicant.cookie)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(transition))

    private fun flushAndClear() {
        entityManager.flush()
        entityManager.clear()
    }

    private data class Applicant(val username: String, val accountId: Long, val profileId: Long, val cookie: Cookie)

    @TestConfiguration
    class Fixtures {
        @Bean
        fun scheduler(): Scheduler = mockk(relaxed = true)

        @Bean
        @Primary
        fun fixtureProfilePictureService(): ProfilePictureService = mockk {
            every { get(any(), any()) } returns Result.success(
                ProfilePicture("fixture-picture", URI.create("https://example.test/picture.png"))
            )
        }
    }
}
