package ch.streckeisen.mycv.backend.account.verification

import ch.streckeisen.mycv.backend.account.AccountDetailsEntity
import ch.streckeisen.mycv.backend.account.ApplicantAccountEntity
import ch.streckeisen.mycv.backend.account.ApplicantAccountRepository
import ch.streckeisen.mycv.backend.account.ApplicantAccountService
import ch.streckeisen.mycv.backend.account.dto.AccountUpdateDto
import ch.streckeisen.mycv.backend.exceptions.LocalizedException
import com.github.kagkarlsson.scheduler.Scheduler
import io.mockk.mockk
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(properties = ["db-scheduler.enabled=false", "management.health.mail.enabled=false"])
@ActiveProfiles("test")
class AccountVerificationIntegrationTest {
    @Autowired
    private lateinit var accounts: ApplicantAccountRepository

    @Autowired
    private lateinit var accountService: ApplicantAccountService

    @Autowired
    private lateinit var tokens: AccountVerificationRepository

    @Autowired
    private lateinit var verification: AccountVerificationService

    @Autowired
    private lateinit var transactions: TransactionTemplate

    @MockitoBean
    private lateinit var mailSender: JavaMailSender

    private lateinit var username: String
    private lateinit var originalAddress: String
    private lateinit var updatedAddress: String
    private var accountId: Long = 0

    @BeforeEach
    fun createSyntheticAccount() {
        username = "verification-${UUID.randomUUID()}"
        originalAddress = "$username@example.com"
        updatedAddress = "$username@mycvhub.com"
        accountId = accounts.save(
            ApplicantAccountEntity(
                username, "synthetic-password-hash", false, false,
                accountDetails = AccountDetailsEntity(
                    "Test", "Applicant", originalAddress, "+41791234567",
                    LocalDate.of(1990, 1, 1), "Main Street", "1", "8000", "Zurich", "CH", "en"
                )
            )
        ).id!!
        Mockito.`when`(mailSender.createMimeMessage()).thenAnswer {
            MimeMessage(Session.getInstance(Properties()))
        }
    }

    @Test
    fun addressChangesInvalidateTokensAndPreserveResendCooldown() {
        verification.generateVerificationToken(accountId).getOrThrow()
        val originalToken = currentToken().token
        val issuedAt = currentAccount().lastVerificationIssuedAt

        accountService.update(accountId, updateFor(updatedAddress)).getOrThrow()
        assertFalse(currentAccount().isVerified)
        assertEquals(issuedAt, currentAccount().lastVerificationIssuedAt)
        val cooldown = verification.generateVerificationToken(accountId).exceptionOrNull() as LocalizedException
        assertTrue(cooldown.messageKey.endsWith(".tokenGenerationBlocked"))

        accountService.update(accountId, updateFor(originalAddress)).getOrThrow()
        assertTrue(verification.verifyToken(accountId, originalToken).isFailure)
        assertFalse(currentAccount().isVerified)
        Mockito.verify(mailSender, Mockito.times(1)).send(Mockito.any(MimeMessage::class.java))

        transactions.executeWithoutResult {
            accounts.findByIdForUpdate(accountId).orElseThrow().lastVerificationIssuedAt =
                LocalDateTime.now().minusHours(1)
        }
        verification.generateVerificationToken(accountId).getOrThrow()
        verification.verifyToken(accountId, currentToken().token).getOrThrow()

        val version = currentAccount().emailVersion
        accountService.update(accountId, updateFor(originalAddress)).getOrThrow()
        assertTrue(currentAccount().isVerified)
        assertEquals(version, currentAccount().emailVersion)
    }

    @Test
    fun concurrentAddressChangeAndVerificationLeaveNewAddressUnverified() {
        verification.generateVerificationToken(accountId).getOrThrow()
        val originalToken = currentToken().token

        val (update, _) = concurrently(
            { accountService.update(accountId, updateFor(updatedAddress)) },
            { verification.verifyToken(accountId, originalToken) }
        )

        update.getOrThrow()
        assertEquals(updatedAddress, accountService.findById(accountId).getOrThrow().email)
        assertFalse(currentAccount().isVerified)
        assertTrue(verification.verifyToken(accountId, originalToken).isFailure)
    }

    @Test
    fun concurrentRedemptionSucceedsAtMostOnce() {
        verification.generateVerificationToken(accountId).getOrThrow()
        val token = currentToken().token

        val (first, second) = concurrently(
            { verification.verifyToken(accountId, token) },
            { verification.verifyToken(accountId, token) }
        )

        assertEquals(1, listOf(first, second).count { it.isSuccess })
        assertTrue(currentAccount().isVerified)
        assertTrue(tokens.findByAccountId(accountId).isEmpty)
    }

    @Test
    fun rollbackDiscardsIssuanceAndDoesNotSendMail() {
        transactions.executeWithoutResult { transaction ->
            verification.generateVerificationToken(accountId).getOrThrow()
            transaction.setRollbackOnly()
        }

        Mockito.verify(mailSender, Mockito.never()).send(Mockito.any(MimeMessage::class.java))
        assertTrue(tokens.findByAccountId(accountId).isEmpty)
        assertEquals(null, currentAccount().lastVerificationIssuedAt)
    }

    private fun currentAccount() = accounts.findById(accountId).orElseThrow()

    private fun currentToken() = tokens.findByAccountId(accountId).orElseThrow()

    private fun updateFor(email: String) = AccountUpdateDto(
        username, "Test", "Applicant", email, "+41791234567", LocalDate.of(1990, 1, 1),
        "Main Street", "1", "8000", "Zurich", "CH", "en"
    )

    private fun <A, B> concurrently(first: () -> A, second: () -> B): Pair<A, B> {
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { executor ->
            val one = executor.submit<A> {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                first()
            }
            val two = executor.submit<B> {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                second()
            }
            check(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            return one.get(10, TimeUnit.SECONDS) to two.get(10, TimeUnit.SECONDS)
        }
    }

    @TestConfiguration
    class SchedulerTestConfiguration {
        @Bean
        fun scheduler(): Scheduler = mockk(relaxed = true)
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            // Use an empty, disposable local PostgreSQL database to test the Liquibase schema and row locking.
            val postgresUrl = System.getenv("EMAIL_VERIFICATION_TEST_POSTGRES_URL")
            if (postgresUrl == null) {
                registry.add("spring.datasource.url") { "jdbc:h2:mem:email-verification;DB_CLOSE_DELAY=-1" }
                registry.add("spring.datasource.username") { "sa" }
                registry.add("spring.datasource.password") { "" }
                registry.add("spring.jpa.hibernate.ddl-auto") { "create-drop" }
            } else {
                require(postgresUrl.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/mycv_verification_test(?:_[a-z0-9_]+)?"))) {
                    "Use a disposable PostgreSQL database named mycv_verification_test on loopback"
                }
                registry.add("spring.datasource.url") { postgresUrl }
                registry.add("spring.datasource.username") { System.getenv("EMAIL_VERIFICATION_TEST_POSTGRES_USER") ?: "postgres" }
                registry.add("spring.datasource.password") { System.getenv("EMAIL_VERIFICATION_TEST_POSTGRES_PASSWORD") ?: "" }
                registry.add("spring.liquibase.enabled") { true }
            }
        }
    }
}
