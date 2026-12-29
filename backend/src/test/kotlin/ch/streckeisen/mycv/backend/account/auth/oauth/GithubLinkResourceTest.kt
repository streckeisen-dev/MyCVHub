package ch.streckeisen.mycv.backend.account.auth.oauth

import ch.streckeisen.mycv.backend.account.AccountDetailsEntity
import ch.streckeisen.mycv.backend.account.ApplicantAccountEntity
import ch.streckeisen.mycv.backend.account.ApplicantAccountRepository
import ch.streckeisen.mycv.backend.account.auth.ACCESS_TOKEN_NAME
import ch.streckeisen.mycv.backend.account.auth.AuthTokenService
import ch.streckeisen.mycv.backend.exceptions.LocalizedException
import ch.streckeisen.mycv.backend.github.GithubService
import com.github.kagkarlsson.scheduler.Scheduler
import io.mockk.every
import io.mockk.mockk
import jakarta.persistence.EntityManager
import jakarta.servlet.Filter
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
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
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpHeaders
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.security.oauth2.core.OAuth2AccessToken
import org.springframework.security.oauth2.core.user.DefaultOAuth2User
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.context.WebApplicationContext
import org.springframework.web.util.UriComponentsBuilder
import org.springframework.web.util.UriUtils
import tools.jackson.databind.ObjectMapper
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val LINK_PATH = "/api/oauth/github/link"
private const val REQUEST_HEADER = "X-Requested-With"
private const val REQUEST_VALUE = "XMLHttpRequest"
private const val OWNER_EMAIL = "link-owner@example.test"
private const val GITHUB_ID = "12345"

@SpringBootTest(properties = ["db-scheduler.enabled=false"])
@ActiveProfiles("test")
@AutoConfigureTestDatabase(connection = EmbeddedDatabaseConnection.H2)
@Transactional
class GithubLinkResourceTest {
    @Autowired private lateinit var webContext: WebApplicationContext
    @Autowired @Qualifier("springSecurityFilterChain") private lateinit var securityFilter: Filter
    @Autowired private lateinit var accounts: ApplicantAccountRepository
    @Autowired private lateinit var integrations: OauthIntegrationRepository
    @Autowired private lateinit var links: GithubLinkService
    @Autowired private lateinit var pendingLinks: PendingGithubLinkRepository
    @Autowired private lateinit var entityManager: EntityManager
    @Autowired private lateinit var authTokens: AuthTokenService
    @Autowired private lateinit var registrations: ClientRegistrationRepository
    @Autowired private lateinit var authorizedClients: OAuth2AuthorizedClientService
    @Autowired private lateinit var authorizationRequests: OAuth2AuthorizationRequestCookieRepository
    @Autowired private lateinit var successHandler: OAuth2SuccessHandler
    @Autowired private lateinit var json: ObjectMapper

    private lateinit var mvc: MockMvc
    private lateinit var owner: ApplicantAccountEntity
    private lateinit var other: ApplicantAccountEntity

    @BeforeEach
    fun setup() {
        mvc = MockMvcBuilders.webAppContextSetup(webContext)
            .addFilters<DefaultMockMvcBuilder>(securityFilter)
            .build()
        owner = createApplicant("Link-Owner@example.test")
        other = createApplicant("link-other@example.test")
    }

    @Test
    fun linkingRequiresSignedInInitiationAndConfirmationByTheSameApplicant() {
        mvc.perform(post(LINK_PATH).header(REQUEST_HEADER, REQUEST_VALUE))
            .andExpect(status().isUnauthorized)
        mvc.perform(post(LINK_PATH).cookie(cookie(owner)))
            .andExpect(status().is4xxClientError)

        val started = mvc.perform(post(LINK_PATH).cookie(cookie(owner)).header(REQUEST_HEADER, REQUEST_VALUE))
            .andExpect(status().isOk)
            .andReturn().response
        val url = json.readTree(started.contentAsString).path("authorizationUrl").asString()
        val query = UriComponentsBuilder.fromUriString(url).build().queryParams
        val scope = UriUtils.decode(checkNotNull(query.getFirst("scope")), Charsets.UTF_8)
        assertEquals(setOf("read:user", "user:email"), scope.split(" ").toSet())
        val state = UriUtils.decode(checkNotNull(query.getFirst("state")), Charsets.UTF_8)
        val savedCookie = checkNotNull(started.getHeader(HttpHeaders.SET_COOKIE)).substringBefore(';').split('=', limit = 2)
        val callback = MockHttpServletRequest().apply {
            setCookies(Cookie(savedCookie[0], savedCookie[1]))
            setParameter("state", state)
        }
        assertEquals(owner.id, authorizationRequests.githubLinkAccount(callback))
        val response = MockHttpServletResponse()
        successHandler.onAuthenticationSuccess(callback, response, githubAuthentication())
        val confirmationId = checkNotNull(response.redirectedUrl).substringAfter("?githubLink=")
        assertFalse(response.containsHeader(HttpHeaders.SET_COOKIE))
        assertFalse(integrations.existsById(OAuthEntityId(GITHUB_ID, OAuthType.GITHUB)))

        mvc.perform(get("$LINK_PATH/{id}", confirmationId).cookie(cookie(other)))
            .andExpect(status().isBadRequest)
        mvc.perform(post("$LINK_PATH/{id}", confirmationId).cookie(cookie(other)).header(REQUEST_HEADER, REQUEST_VALUE))
            .andExpect(status().isBadRequest)
        mvc.perform(get("$LINK_PATH/{id}", confirmationId).cookie(cookie(owner)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.githubLogin").value("github-owner"))
        mvc.perform(post("$LINK_PATH/{id}", confirmationId).cookie(cookie(owner)).header(REQUEST_HEADER, REQUEST_VALUE))
            .andExpect(status().isNoContent)
        assertEquals(owner.id, integrations.findById(OAuthEntityId(GITHUB_ID, OAuthType.GITHUB)).orElseThrow().account.id)
        mvc.perform(post("$LINK_PATH/{id}", confirmationId).cookie(cookie(owner)).header(REQUEST_HEADER, REQUEST_VALUE))
            .andExpect(status().isBadRequest)
    }

    @Test
    fun githubSignInWithDifferentlyCapitalizedEmailRequiresExplicitLinking() {
        val accountCount = accounts.count()
        val response = MockHttpServletResponse()

        successHandler.onAuthenticationSuccess(MockHttpServletRequest(), response, githubAuthentication())

        assertEquals("http://localhost:3000/ui/login/oauth-failure?linkRequired=true", response.redirectedUrl)
        assertEquals(accountCount, accounts.count())
        assertFalse(response.containsHeader(HttpHeaders.SET_COOKIE))
        assertFalse(integrations.existsById(OAuthEntityId(GITHUB_ID, OAuthType.GITHUB)))
    }

    @Test
    fun changingEmailVersionInvalidatesPendingConfirmation() {
        val id = links.prepare(owner.id!!, GITHUB_ID, "github-owner", OWNER_EMAIL)
        owner.emailVersion++
        mvc.perform(post("$LINK_PATH/{id}", id).cookie(cookie(owner)).header(REQUEST_HEADER, REQUEST_VALUE))
            .andExpect(status().isBadRequest)
        assertFalse(integrations.existsById(OAuthEntityId(GITHUB_ID, OAuthType.GITHUB)))
    }

    @Test
    fun onlyTheOwnerCanCancelAndCancellationPreventsConfirmation() {
        val id = links.prepare(owner.id!!, GITHUB_ID, "github-owner", OWNER_EMAIL)
        mvc.perform(delete("$LINK_PATH/{id}", id).cookie(cookie(other)).header(REQUEST_HEADER, REQUEST_VALUE))
            .andExpect(status().isNoContent)
        mvc.perform(get("$LINK_PATH/{id}", id).cookie(cookie(owner)))
            .andExpect(status().isOk)

        mvc.perform(delete("$LINK_PATH/{id}", id).cookie(cookie(owner)).header(REQUEST_HEADER, REQUEST_VALUE))
            .andExpect(status().isNoContent)
        entityManager.clear()

        assertFalse(pendingLinks.existsById(owner.id!!))
        mvc.perform(post("$LINK_PATH/{id}", id).cookie(cookie(owner)).header(REQUEST_HEADER, REQUEST_VALUE))
            .andExpect(status().isBadRequest)
        assertFalse(integrations.existsById(OAuthEntityId(GITHUB_ID, OAuthType.GITHUB)))
    }

    @Test
    fun cleanupDeletesExpiredRequestsAndPreservesActiveRequests() {
        links.prepare(owner.id!!, GITHUB_ID, "github-owner", OWNER_EMAIL)
        links.prepare(other.id!!, "67890", "github-other", other.username)
        pendingLinks.findById(owner.id!!).orElseThrow().expiresAt = Instant.now().minusSeconds(1)

        links.removeExpiredLinks()
        entityManager.clear()

        assertFalse(pendingLinks.existsById(owner.id!!))
        assertEquals("github-other", pendingLinks.findById(other.id!!).orElseThrow().githubLogin)
    }

    @Test
    fun expiredConfirmationIsRejectedBeforeCleanup() {
        val id = links.prepare(owner.id!!, GITHUB_ID, "github-owner", OWNER_EMAIL)
        pendingLinks.findById(owner.id!!).orElseThrow().expiresAt = Instant.now().minusSeconds(1)

        mvc.perform(get("$LINK_PATH/{id}", id).cookie(cookie(owner)))
            .andExpect(status().isBadRequest)
        mvc.perform(post("$LINK_PATH/{id}", id).cookie(cookie(owner)).header(REQUEST_HEADER, REQUEST_VALUE))
            .andExpect(status().isBadRequest)

        assertFalse(integrations.existsById(OAuthEntityId(GITHUB_ID, OAuthType.GITHUB)))
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun concurrentConfirmationsCanOnlyAssignTheGithubIdentityOnce() {
        val githubIdentity = OAuthEntityId(GITHUB_ID, OAuthType.GITHUB)
        val applicants = listOf(owner, other)
        val executor = Executors.newFixedThreadPool(applicants.size)
        try {
            val ready = CountDownLatch(applicants.size)
            val start = CountDownLatch(1)
            val attempts = applicants.map { account ->
                val accountId = account.id!!
                val confirmation = links.prepare(accountId, GITHUB_ID, "shared-github-user", account.username)
                executor.submit<Pair<Long, Result<Unit>>> {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    accountId to runCatching { links.confirm(accountId, confirmation) }
                }
            }
            check(ready.await(5, TimeUnit.SECONDS))
            start.countDown()

            val results = attempts.map { it.get(10, TimeUnit.SECONDS) }
            val winner = results.single { (_, result) -> result.isSuccess }.first
            val failure = results.single { (_, result) -> result.isFailure }.second.exceptionOrNull()
            assertEquals(
                "ch.streckeisen.mycv.account.githubLink.unavailable",
                assertInstanceOf(LocalizedException::class.java, failure).messageKey
            )
            assertEquals(winner, integrations.findById(githubIdentity).orElseThrow().account.id)
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(10, TimeUnit.SECONDS)
            integrations.deleteById(githubIdentity)
            applicants.forEach { account ->
                pendingLinks.deleteById(account.id!!)
                accounts.deleteById(account.id!!)
            }
        }
    }

    @Test
    fun duplicateInsertAfterAvailabilityCheckReturnsLinkUnavailable() {
        val accountId = owner.id!!
        val confirmationId = UUID.randomUUID()
        val pending = PendingGithubLink(
            accountId, confirmationId, GITHUB_ID, "github-owner", owner.emailVersion, Instant.now().plusSeconds(60)
        )
        val accountRepository = mockk<ApplicantAccountRepository> {
            every { findByIdForUpdate(accountId) } returns Optional.of(owner)
        }
        val pendingRepository = mockk<PendingGithubLinkRepository> {
            every { findById(accountId) } returns Optional.of(pending)
            every { deleteConfirmation(accountId, confirmationId) } returns 1
        }
        val integrationRepository = mockk<OauthIntegrationRepository> {
            every { existsById(OAuthEntityId(GITHUB_ID, OAuthType.GITHUB)) } returns false
            every { existsByAccountIdAndIdType(accountId, OAuthType.GITHUB) } returns false
            every { insert(GITHUB_ID, OAuthType.GITHUB.name, accountId) } throws
                DataIntegrityViolationException("Duplicate identity", SQLException("Unique violation", "23505"))
        }

        val service = GithubLinkService(accountRepository, integrationRepository, pendingRepository)
        val failure = runCatching { service.confirm(accountId, confirmationId) }.exceptionOrNull()
        assertEquals(
            "ch.streckeisen.mycv.account.githubLink.unavailable",
            assertInstanceOf(LocalizedException::class.java, failure).messageKey
        )
    }

    private fun githubAuthentication(): OAuth2AuthenticationToken {
        val user = DefaultOAuth2User(
            listOf(SimpleGrantedAuthority("OAUTH2_USER")),
            mapOf("id" to GITHUB_ID, "login" to "github-owner"),
            "id"
        )
        val authentication = OAuth2AuthenticationToken(user, user.authorities, "github")
        val now = Instant.now()
        val token = OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "test-token", now, now.plusSeconds(300))
        authorizedClients.saveAuthorizedClient(
            OAuth2AuthorizedClient(checkNotNull(registrations.findByRegistrationId("github")), authentication.name, token),
            authentication
        )
        return authentication
    }

    private fun createApplicant(email: String) = accounts.save(
        ApplicantAccountEntity(
            username = email, password = "fixture-password", isOAuthUser = false, isVerified = true,
            accountDetails = AccountDetailsEntity(
                firstName = "Test", lastName = "Applicant", email = email, phone = "+41790000000",
                birthday = LocalDate.of(1990, 1, 1), street = "Main Street", houseNumber = "1",
                postcode = "8000", city = "Zurich", country = "CH", language = "en"
            )
        )
    )

    private fun cookie(account: ApplicantAccountEntity) =
        Cookie(ACCESS_TOKEN_NAME, authTokens.generateAuthData(account.username).getOrThrow().accessToken)

    @TestConfiguration
    class Fixtures {
        @Bean
        fun scheduler(): Scheduler = mockk(relaxed = true)

        @Bean
        @Primary
        fun fixtureGithubService(): GithubService = mockk {
            every { getUserEmail(GITHUB_ID, "test-token") } returns Result.success(OWNER_EMAIL)
        }
    }
}
