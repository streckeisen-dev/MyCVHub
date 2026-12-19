package ch.streckeisen.mycv.backend.account.auth.oauth

import ch.streckeisen.mycv.backend.account.AccountStatus
import ch.streckeisen.mycv.backend.account.ApplicantAccountRepository
import ch.streckeisen.mycv.backend.exceptions.LocalizedException
import ch.streckeisen.mycv.backend.locale.MYCV_KEY_PREFIX
import jakarta.persistence.Entity
import jakarta.persistence.Id
import org.springframework.data.repository.CrudRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.Duration
import java.util.UUID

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

interface PendingGithubLinkRepository : CrudRepository<PendingGithubLink, Long>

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

    @Transactional
    fun confirm(accountId: Long, confirmationId: UUID) {
        val account = accounts.findByIdForUpdate(accountId).orElseThrow { LocalizedException(LINK_UNAVAILABLE) }
        val pending = findPending(accountId, confirmationId)
        if (AccountStatus.ofAccount(account) != AccountStatus.VERIFIED || account.emailVersion != pending.emailVersion) {
            throw LocalizedException(LINK_UNAVAILABLE)
        }
        requireAvailable(accountId, pending.githubId)
        // Insert-only. A concurrent attempt for the same GitHub ID cannot reassign an existing link.
        integrations.insert(pending.githubId, OAuthType.GITHUB.name, accountId)
        pendingLinks.delete(pending)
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
