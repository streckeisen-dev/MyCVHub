package ch.streckeisen.mycv.backend.account.verification

import ch.streckeisen.mycv.backend.account.AccountDetailsEntity
import ch.streckeisen.mycv.backend.account.ApplicantAccountEntity
import ch.streckeisen.mycv.backend.account.ApplicantAccountRepository
import ch.streckeisen.mycv.backend.email.AccountVerificationEmail
import ch.streckeisen.mycv.backend.exceptions.LocalizedException
import ch.streckeisen.mycv.backend.locale.MYCV_KEY_PREFIX
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationEventPublisher
import java.time.LocalDateTime
import java.util.Optional

private const val ACCOUNT_ID = 1L
private const val CURRENT_EMAIL = "applicant@example.test"
private const val CURRENT_EMAIL_VERSION = 2L
private const val VERIFICATION_TOKEN_EXPIRATION_HOURS = 2L
private const val TOKEN_GENERATION_BLOCK_MINUTES = 5L

class AccountVerificationServiceTest {
    private lateinit var verificationRepository: AccountVerificationRepository
    private lateinit var eventPublisher: ApplicationEventPublisher
    private lateinit var accountRepository: ApplicantAccountRepository
    private lateinit var service: AccountVerificationService
    private lateinit var account: ApplicantAccountEntity

    @BeforeEach
    fun setup() {
        account = ApplicantAccountEntity(
            username = "applicant",
            password = null,
            isOAuthUser = false,
            isVerified = false,
            id = ACCOUNT_ID,
            accountDetails = mockk<AccountDetailsEntity> { every { email } returns CURRENT_EMAIL },
            emailVersion = CURRENT_EMAIL_VERSION
        )
        verificationRepository = mockk(relaxUnitFun = true) {
            every { findByAccountId(ACCOUNT_ID) } returns Optional.empty()
            every { save(any()) } answers { firstArg() }
        }
        eventPublisher = mockk(relaxUnitFun = true)
        accountRepository = mockk {
            every { findByIdForUpdate(any()) } returns Optional.empty()
            every { findByIdForUpdate(ACCOUNT_ID) } returns Optional.of(account)
        }
        service = AccountVerificationService(
            verificationRepository,
            eventPublisher,
            accountRepository,
            SimpleMeterRegistry(),
            VERIFICATION_TOKEN_EXPIRATION_HOURS,
            TOKEN_GENERATION_BLOCK_MINUTES
        )
    }

    @Test
    fun currentTokenIsConsumedAndVerifiesAccount() {
        val verification = storeToken()
        account.accountVerification = verification

        service.verifyToken(ACCOUNT_ID, verification.token).getOrThrow()

        assertTrue(account.isVerified)
        verify(exactly = 1) { verificationRepository.delete(verification) }
    }

    @Test
    fun legacyTokenIsRejected() {
        val verification = storeToken(version = null)

        assertRejected(service.verifyToken(ACCOUNT_ID, verification.token), "tokenStale")
    }

    @Test
    fun tokenForAnEarlierAddressVersionIsRejected() {
        val verification = storeToken(version = CURRENT_EMAIL_VERSION - 1)

        assertRejected(service.verifyToken(ACCOUNT_ID, verification.token), "tokenStale")
    }

    @Test
    fun expiredTokenIsRejected() {
        val verification = storeToken(expiry = LocalDateTime.now().minusMinutes(1))

        assertRejected(service.verifyToken(ACCOUNT_ID, verification.token), "tokenExpired")
    }

    @Test
    fun incorrectTokenIsRejected() {
        storeToken()

        assertRejected(service.verifyToken(ACCOUNT_ID, "incorrect-token"), "tokenInvalid")
    }

    @Test
    fun missingTokenIsRejected() {
        assertRejected(service.verifyToken(ACCOUNT_ID, "test-token"), "noToken")
    }

    @Test
    fun issuanceBindsTheCurrentVersionAndCapturesTheRecipient() {
        val dispatch = slot<AccountVerificationEmail>()
        every { eventPublisher.publishEvent(capture(dispatch)) } answers { }
        val verification = slot<AccountVerificationEntity>()
        every { verificationRepository.save(capture(verification)) } answers { firstArg() }

        service.generateVerificationToken(ACCOUNT_ID).getOrThrow()

        assertEquals(CURRENT_EMAIL_VERSION, verification.captured.emailVersion)
        assertEquals(CURRENT_EMAIL, dispatch.captured.address)
        assertEquals(verification.captured.token, dispatch.captured.token)
        assertNotNull(account.lastVerificationIssuedAt)
    }

    @Test
    fun resendCooldownAppliesWithoutAnOutstandingToken() {
        account.lastVerificationIssuedAt = LocalDateTime.now()

        val result = service.generateVerificationToken(ACCOUNT_ID)

        assertError(result, "tokenGenerationBlocked")
        verify(exactly = 0) { eventPublisher.publishEvent(any<AccountVerificationEmail>()) }
        verify(exactly = 0) { verificationRepository.save(any()) }
    }

    @Test
    fun legacyTokenRetainsItsResendCooldown() {
        storeToken(
            version = null,
            expiry = LocalDateTime.now().plusHours(VERIFICATION_TOKEN_EXPIRATION_HOURS)
        )

        assertError(service.generateVerificationToken(ACCOUNT_ID), "tokenGenerationBlocked")
    }

    @Test
    fun issuanceRejectsUnknownAndAlreadyVerifiedAccounts() {
        assertTrue(service.generateVerificationToken(99).isFailure)
        account.isVerified = true
        assertError(service.generateVerificationToken(ACCOUNT_ID), "alreadyVerified")

        verify(exactly = 0) { verificationRepository.save(any()) }
        verify(exactly = 0) { eventPublisher.publishEvent(any<AccountVerificationEmail>()) }
    }

    private fun storeToken(
        version: Long? = CURRENT_EMAIL_VERSION,
        expiry: LocalDateTime = LocalDateTime.now().plusMinutes(10)
    ): AccountVerificationEntity {
        val verification = AccountVerificationEntity("test-token", expiry, account, id = 1, emailVersion = version)
        every { verificationRepository.findByAccountId(ACCOUNT_ID) } returns Optional.of(verification)
        return verification
    }

    private fun assertRejected(result: Result<Unit>, expectedError: String) {
        assertError(result, expectedError)
        assertFalse(account.isVerified)
        verify(exactly = 0) { verificationRepository.delete(any()) }
    }

    private fun assertError(result: Result<Unit>, expectedError: String) {
        val exception = result.exceptionOrNull() as LocalizedException
        assertEquals("$MYCV_KEY_PREFIX.account.verification.$expectedError", exception.messageKey)
    }
}
