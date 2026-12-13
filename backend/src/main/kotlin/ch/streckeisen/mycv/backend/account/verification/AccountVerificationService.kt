package ch.streckeisen.mycv.backend.account.verification

import ch.streckeisen.mycv.backend.account.ApplicantAccountRepository
import ch.streckeisen.mycv.backend.email.AccountVerificationEmail
import ch.streckeisen.mycv.backend.exceptions.LocalizedException
import ch.streckeisen.mycv.backend.locale.MYCV_KEY_PREFIX
import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID
import kotlin.jvm.optionals.getOrElse
import kotlin.jvm.optionals.getOrNull

private const val VERIFICATION_KEY = "${MYCV_KEY_PREFIX}.account.verification"
private val logger = KotlinLogging.logger { }

@Service
class AccountVerificationService(
    private val accountVerificationRepository: AccountVerificationRepository,
    private val eventPublisher: ApplicationEventPublisher,
    private val applicantAccountRepository: ApplicantAccountRepository,
    meterRegistry: MeterRegistry,
    @param:Value($$"${my-cv.account.verification.token-expiration-hours}")
    private val verificationTokenExpirationHours: Long,
    @param:Value($$"${my-cv.account.verification.token-generation-block-minutes}")
    private val tokenGenerationBlockMinutes: Long
) {
    private val staleTokenCounter = meterRegistry.counter("mycv.account.verification.stale_token")

    @Transactional
    fun generateVerificationToken(accountId: Long): Result<Unit> {
        val account = applicantAccountRepository.findByIdForUpdate(accountId)
            .getOrElse { return Result.failure(LocalizedException("${MYCV_KEY_PREFIX}.account.notFound")) }

        if (account.isVerified) {
            return Result.failure(LocalizedException("$VERIFICATION_KEY.alreadyVerified"))
        }

        val email = account.accountDetails?.email
            ?: return Result.failure(LocalizedException("$VERIFICATION_KEY.noEmail"))
        val existingToken = accountVerificationRepository.findByAccountId(accountId).getOrNull()
        val now = LocalDateTime.now()
        // Preserve the cooldown for tokens issued before the separate timestamp was introduced.
        val lastIssuedAt = account.lastVerificationIssuedAt
            ?: existingToken?.expirationDate?.minusHours(verificationTokenExpirationHours)
        val resendAt = lastIssuedAt?.plusMinutes(tokenGenerationBlockMinutes)
        if (resendAt != null && now.isBefore(resendAt)) {
            val retryInMinutes = Duration.between(now, resendAt).toMinutes() + 1
            return Result.failure(LocalizedException("$VERIFICATION_KEY.tokenGenerationBlocked", retryInMinutes.toString()))
        }

        val token = UUID.randomUUID().toString()
        val expiresAt = now.plusHours(verificationTokenExpirationHours)
        val verification = existingToken ?: AccountVerificationEntity(token, expiresAt, account)
        verification.token = token
        verification.expirationDate = expiresAt
        verification.emailVersion = account.emailVersion
        accountVerificationRepository.save(verification)
        account.lastVerificationIssuedAt = now

        eventPublisher.publishEvent(AccountVerificationEmail(accountId, account.username, email, token))
        return Result.success(Unit)
    }

    @Transactional
    fun verifyToken(accountId: Long, token: String): Result<Unit> {
        val account = applicantAccountRepository.findByIdForUpdate(accountId)
            .getOrElse { return Result.failure(LocalizedException("${MYCV_KEY_PREFIX}.account.notFound")) }

        val verification = accountVerificationRepository.findByAccountId(accountId)
            .getOrElse { return Result.failure(LocalizedException("$VERIFICATION_KEY.noToken")) }

        if (verification.emailVersion != account.emailVersion || account.accountDetails == null) {
            staleTokenCounter.increment()
            return Result.failure(LocalizedException("$VERIFICATION_KEY.tokenStale"))
        }

        if (!LocalDateTime.now().isBefore(verification.expirationDate)) {
            return Result.failure(LocalizedException("$VERIFICATION_KEY.tokenExpired"))
        }

        if (verification.token != token) {
            logger.warn { "[Account $accountId] Verification token is invalid" }
            return Result.failure(LocalizedException("$VERIFICATION_KEY.tokenInvalid"))
        }

        account.accountVerification = null
        accountVerificationRepository.delete(verification)
        account.isVerified = true

        logger.debug { "[Account $accountId] Successfully verified account" }
        return Result.success(Unit)
    }
}
