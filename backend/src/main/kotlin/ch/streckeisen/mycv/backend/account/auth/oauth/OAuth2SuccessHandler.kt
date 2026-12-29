package ch.streckeisen.mycv.backend.account.auth.oauth

import ch.streckeisen.mycv.backend.account.ApplicantAccountEntity
import ch.streckeisen.mycv.backend.account.auth.AuthTokenService
import ch.streckeisen.mycv.backend.admin.activity.ActivityEventType
import ch.streckeisen.mycv.backend.admin.activity.UserActivityEventPublisher
import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpHeaders
import org.springframework.security.authentication.InternalAuthenticationServiceException
import org.springframework.security.core.AuthenticationException
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken
import org.springframework.security.web.authentication.AuthenticationSuccessHandler
import org.springframework.stereotype.Component
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private val logger = KotlinLogging.logger {}

private const val OAUTH_SUCCESS_REDIRECT = "login/oauth-success"

@Component
class OAuth2SuccessHandler(
    private val authTokenService: AuthTokenService,
    private val oAuthIntegrationService: OAuthIntegrationService,
    private val authorizationRequests: OAuth2AuthorizationRequestCookieRepository,
    private val githubLinks: GithubLinkService,
    private val failureHandler: OAuth2FailureHandler,
    private val userActivityEventPublisher: UserActivityEventPublisher,
    @param:Value(value = $$"${my-cv.frontend.base-url}")
    private val frontendBaseUrl: String,
) : AuthenticationSuccessHandler {
    override fun onAuthenticationSuccess(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authentication: Authentication
    ) {
        val oauthAuthentication = authentication as OAuth2AuthenticationToken
        val linkAccount = authorizationRequests.githubLinkAccount(request)
        try {
            val oauthId = oauthAuthentication.principal.attributes["id"]?.toString()
                ?: throw InternalAuthenticationServiceException("GitHub identity unavailable")
            if (oauthAuthentication.authorizedClientRegistrationId != "github") {
                throw InternalAuthenticationServiceException("Unsupported OAuth integration")
            }
            if (linkAccount != null) {
                val githubLogin = oauthAuthentication.principal.attributes["login"] as? String
                    ?: throw InternalAuthenticationServiceException("GitHub username unavailable")
                val email = oAuthIntegrationService.verifiedGithubEmail(oauthAuthentication, oauthId).getOrThrow()
                val confirmation = githubLinks.prepare(linkAccount, oauthId, githubLogin, email)
                response.sendRedirect("${frontendBaseUrl}/account?githubLink=$confirmation")
                return
            }
            val account = oAuthIntegrationService.getOrCreateOAuthAccount(
                oauthAuthentication, oauthId, OAuthType.GITHUB
            ).getOrThrow()
            signIn(request, response, account)
        } catch (ex: AuthenticationException) {
            failureHandler.onAuthenticationFailure(request, response, ex)
        } catch (ex: Exception) {
            logger.warn { "Unable to complete GitHub authorization: ${ex.javaClass.simpleName}" }
            failureHandler.onAuthenticationFailure(
                request, response, InternalAuthenticationServiceException("Unable to complete GitHub authorization")
            )
        }
    }

    private fun signIn(
        request: HttpServletRequest,
        response: HttpServletResponse,
        account: ApplicantAccountEntity
    ) {
        authTokenService.generateAuthData(account.username)
            .onSuccess { authTokens ->
                userActivityEventPublisher.publish(account.id!!, ActivityEventType.LOGIN)
                val accessCookie =
                    authTokenService.createAccessCookie(authTokens.accessToken, authTokens.accessTokenExpirationTime / 1000)
                val refreshCookie =
                    authTokenService.createRefreshCookie(authTokens.refreshToken, authTokens.refreshTokenExpirationTime / 1000)
                response.addHeader(HttpHeaders.SET_COOKIE, accessCookie.toString())
                response.addHeader(HttpHeaders.SET_COOKIE, refreshCookie.toString())

                val state = request.getParameter("state")
                val redirect = if (state != null) {
                    MyCvOAuth2AuthorizationRequestResolver.extractRedirectFromState(state)
                } else null

                val redirectParameter = redirect?.let {
                    "?redirect=${URLEncoder.encode(it, StandardCharsets.UTF_8)}"
                } ?: ""
                response.sendRedirect("${frontendBaseUrl}/$OAUTH_SUCCESS_REDIRECT$redirectParameter")
            }.onFailure { ex -> throw InternalAuthenticationServiceException("Failed to create auth tokens", ex) }
    }
}
