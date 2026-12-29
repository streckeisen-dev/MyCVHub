package ch.streckeisen.mycv.backend.account.auth.oauth

import ch.streckeisen.mycv.backend.account.ApplicantAccountEntity
import ch.streckeisen.mycv.backend.account.ApplicantAccountRepository
import ch.streckeisen.mycv.backend.account.ApplicantAccountService
import ch.streckeisen.mycv.backend.account.auth.AuthTokenService
import ch.streckeisen.mycv.backend.account.auth.AuthTokens
import ch.streckeisen.mycv.backend.account.auth.AuthenticationValidationService
import ch.streckeisen.mycv.backend.account.dto.AccountUpdateDto
import ch.streckeisen.mycv.backend.account.dto.OAuthSignupRequestDto
import ch.streckeisen.mycv.backend.admin.activity.ActivityEventType
import ch.streckeisen.mycv.backend.admin.activity.UserActivityEventPublisher
import ch.streckeisen.mycv.backend.exceptions.LocalizedException
import ch.streckeisen.mycv.backend.exceptions.ValidationException
import ch.streckeisen.mycv.backend.github.GithubService
import ch.streckeisen.mycv.backend.locale.MYCV_KEY_PREFIX
import ch.streckeisen.mycv.backend.locale.MessagesService
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

private const val TERMS_ERROR_KEY = "${MYCV_KEY_PREFIX}.account.validations.termsError"
private const val VALIDATION_ERROR_KEY = "${MYCV_KEY_PREFIX}.account.validations.error"
private const val OAUTH_NOT_FOUND_ERROR_KEY = "${MYCV_KEY_PREFIX}.account.oauth.notFound"

@Service
class OAuthIntegrationService(
    private val oauthIntegrationRepository: OauthIntegrationRepository,
    private val authenticationValidationService: AuthenticationValidationService,
    private val applicantAccountRepository: ApplicantAccountRepository,
    private val authorizedClientService: OAuth2AuthorizedClientService,
    private val githubService: GithubService,
    private val accountService: ApplicantAccountService,
    private val authTokenService: AuthTokenService,
    private val userActivityEventPublisher: UserActivityEventPublisher,
    private val messagesService: MessagesService
) {
    @Transactional(readOnly = true)
    fun findById(oauthId: String, oauthType: OAuthType): Result<OAuthIntegrationEntity> {
        return oauthIntegrationRepository.findById(OAuthEntityId(oauthId, oauthType))
            .map { Result.success(it) }
            .orElse(Result.failure(LocalizedException(OAUTH_NOT_FOUND_ERROR_KEY)))
    }

    @Transactional
    fun getOrCreateOAuthAccount(
        authentication: OAuth2AuthenticationToken,
        oauthId: String,
        oAuthType: OAuthType
    ): Result<ApplicantAccountEntity> {
        return findById(oauthId, oAuthType).fold(
            onSuccess = { oauthIntegration ->
                Result.success(oauthIntegration.account)
            },
            onFailure = {
                createOAuthAccount(authentication, oauthId, oAuthType)
            }
        )
    }

    fun completeSignup(accountId: Long, oauthSignupRequest: OAuthSignupRequestDto): Result<AuthTokens> {
        if (oauthSignupRequest.acceptsTos == null || !oauthSignupRequest.acceptsTos) {
            val validationErrorBuilder = ValidationException.ValidationErrorBuilder()
            validationErrorBuilder.addError("acceptsTos", TERMS_ERROR_KEY)
            return Result.failure(validationErrorBuilder.build(messagesService.getMessage(VALIDATION_ERROR_KEY)))
        }
        val accountUpdate = AccountUpdateDto(
            username = oauthSignupRequest.username,
            firstName = oauthSignupRequest.firstName,
            lastName = oauthSignupRequest.lastName,
            email = oauthSignupRequest.email,
            phone = oauthSignupRequest.phone,
            birthday = oauthSignupRequest.birthday,
            street = oauthSignupRequest.street,
            houseNumber = oauthSignupRequest.houseNumber,
            postcode = oauthSignupRequest.postcode,
            city = oauthSignupRequest.city,
            country = oauthSignupRequest.country,
            language = oauthSignupRequest.language
        )
        val account = accountService.update(accountId, accountUpdate)
            .getOrElse { return Result.failure(it) }
        userActivityEventPublisher.publish(accountId, ActivityEventType.SIGNUP)
        return authTokenService.generateAuthData(account.username)
    }

    private fun createOAuthAccount(
        authentication: OAuth2AuthenticationToken,
        oauthId: String,
        oAuthType: OAuthType
    ): Result<ApplicantAccountEntity> {
        val userEmail = verifiedGithubEmail(authentication, oauthId)
            .getOrElse { return Result.failure(it) }
        if (applicantAccountRepository.existsByAccountDetails_EmailIgnoreCase(userEmail)) {
            return Result.failure(GithubLinkRequiredException())
        }
        return createIncompleteOAuthAccount(userEmail, oAuthType, oauthId)
    }

    fun verifiedGithubEmail(authentication: OAuth2AuthenticationToken, oauthId: String): Result<String> {
        val authorizedClient = authorizedClientService.loadAuthorizedClient<OAuth2AuthorizedClient>(
            authentication.authorizedClientRegistrationId,
            authentication.name
        ) ?: return Result.failure(OAuth2AuthenticationException("No authorized OAuth client found"))
        return githubService.getUserEmail(oauthId, authorizedClient.accessToken.tokenValue)
    }

    private fun createIncompleteOAuthAccount(
        username: String,
        oauthType: OAuthType,
        oauthId: String,
    ): Result<ApplicantAccountEntity> {
        authenticationValidationService.validateOAuthSignupRequest(username)
            .onFailure { return Result.failure(it) }

        val oauthAccount = ApplicantAccountEntity(
            username = username,
            password = null,
            isOAuthUser = true,
            isVerified = false
        )
        val account = applicantAccountRepository.save(oauthAccount)
        oauthIntegrationRepository.insert(oauthId, oauthType.name, account.id!!)
        return Result.success(account)
    }
}

class GithubLinkRequiredException : OAuth2AuthenticationException("Explicit GitHub linking required")
