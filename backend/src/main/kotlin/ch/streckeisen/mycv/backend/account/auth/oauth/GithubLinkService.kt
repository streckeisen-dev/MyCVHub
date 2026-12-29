package ch.streckeisen.mycv.backend.account.auth.oauth

import ch.streckeisen.mycv.backend.account.AccountStatus
import ch.streckeisen.mycv.backend.account.ApplicantAccountRepository
import ch.streckeisen.mycv.backend.exceptions.LocalizedException
import ch.streckeisen.mycv.backend.locale.MYCV_KEY_PREFIX
import jakarta.persistence.Entity
import jakarta.persistence.Id
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.CrudRepository
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID

private const val UNIQUE_VIOLATION_SQL_STATE = "23505"
private val LINK_LIFETIME = Duration.ofMinutes(5)
private const val LINK_UNAVAILABLE = "${MYCV_KEY_PREFIX}.account.githubLink.unavailable"

@Entity
class PendingGithubLink(
    @Id
    var accountId: Long,
    var confirmationId: UUID,
    var githubId: String,
    var githubLogin: String,
    var emailVersion: Long,
    var expiresAt: Instant
)

interface PendingGithubLinkRepository : CrudRepository<PendingGithubLink, Long> {
    @Modifying
    @Query("DELETE FROM PendingGithubLink p WHERE p.accountId = :accountId AND p.confirmationId = :confirmationId")
    fun deleteConfirmation(accountId: Long, confirmationId: UUID): Int

    @Modifying
    @Query("DELETE FROM PendingGithubLink p WHERE p.expiresAt <= :now")
    fun deleteExpired(now: Instant): Int
}

@Service
class GithubLinkService(
    private val accounts: ApplicantAccountRepository,
    private val integrations: OauthIntegrationRepository,
    private val pendingLinks: PendingGithubLinkRepository
) {
    @Transactional
    fun prepare(accountId: Long, githubId: String, githubLogin: String, verifiedEmail: String): UUID {
        val account = accounts.findByIdForUpdate(accountId).orElseThrow { LocalizedException(LINK_UNAVAILABLE) }
        if (AccountStatus.ofAccount(account) != AccountStatus.VERIFIED ||
            !verifiedEmail.equals(account.accountDetails?.email, ignoreCase = true)
        ) {
            throw LocalizedException(LINK_UNAVAILABLE)
        }
        requireAvailable(accountId, githubId)

        val confirmationId = UUID.randomUUID()
        pendingLinks.save(
            PendingGithubLink(accountId, confirmationId, githubId, githubLogin, account.emailVersion,
                Instant.now().plus(LINK_LIFETIME))
        )
        return confirmationId
    }

    @Transactional(readOnly = true)
    fun preview(accountId: Long, confirmationId: UUID): String =
        findPending(accountId, confirmationId).githubLogin

    @Transactional(rollbackFor = [LocalizedException::class])
    fun confirm(accountId: Long, confirmationId: UUID) {
        val account = accounts.findByIdForUpdate(accountId).orElseThrow { LocalizedException(LINK_UNAVAILABLE) }
        val pending = findPending(accountId, confirmationId)
        if (AccountStatus.ofAccount(account) != AccountStatus.VERIFIED || account.emailVersion != pending.emailVersion) {
            throw LocalizedException(LINK_UNAVAILABLE)
        }
        requireAvailable(accountId, pending.githubId)
        if (pendingLinks.deleteConfirmation(accountId, confirmationId) == 0) {
            throw LocalizedException(LINK_UNAVAILABLE)
        }
        // Insert-only. A concurrent attempt for the same GitHub ID cannot reassign an existing link.
        try {
            integrations.insert(pending.githubId, OAuthType.GITHUB.name, accountId)
        } catch (ex: DataIntegrityViolationException) {
            val duplicateIdentity = generateSequence<Throwable>(ex) { it.cause }
                .filterIsInstance<SQLException>()
                .any { it.sqlState == UNIQUE_VIOLATION_SQL_STATE }
            if (!duplicateIdentity) throw ex
            throw LocalizedException(LINK_UNAVAILABLE)
        }
    }

    @Transactional
    fun cancel(accountId: Long, confirmationId: UUID) {
        accounts.findByIdForUpdate(accountId).orElseThrow { LocalizedException(LINK_UNAVAILABLE) }
        pendingLinks.deleteConfirmation(accountId, confirmationId)
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    @Transactional
    fun removeExpiredLinks() {
        pendingLinks.deleteExpired(Instant.now())
    }

    private fun findPending(accountId: Long, confirmationId: UUID): PendingGithubLink =
        pendingLinks.findById(accountId)
            .filter { it.confirmationId == confirmationId && Instant.now().isBefore(it.expiresAt) }
            .orElseThrow { LocalizedException(LINK_UNAVAILABLE) }

    private fun requireAvailable(accountId: Long, githubId: String) {
        if (integrations.existsById(OAuthEntityId(githubId, OAuthType.GITHUB)) ||
            integrations.existsByAccountIdAndIdType(accountId, OAuthType.GITHUB)
        ) {
            throw LocalizedException(LINK_UNAVAILABLE)
        }
    }
}
