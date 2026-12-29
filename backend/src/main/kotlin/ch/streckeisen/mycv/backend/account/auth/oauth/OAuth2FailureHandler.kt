package ch.streckeisen.mycv.backend.account.auth.oauth

import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.security.core.AuthenticationException
import org.springframework.security.web.authentication.AuthenticationFailureHandler
import org.springframework.stereotype.Component

private val logger = KotlinLogging.logger {}

private const val OAUTH_FAILURE_REDIRECT = "login/oauth-failure"

@Component
class OAuth2FailureHandler(
    private val authorizationRequests: OAuth2AuthorizationRequestCookieRepository,
    @param:Value(value = $$"${my-cv.frontend.base-url}")
    private val frontendBaseUrl: String,
) : AuthenticationFailureHandler {
    override fun onAuthenticationFailure(
        request: HttpServletRequest,
        response: HttpServletResponse,
        exception: AuthenticationException
    ) {
        logger.warn { "OAuth2 authentication failed: ${exception.javaClass.simpleName}" }
        val redirect = when {
            authorizationRequests.githubLinkAccount(request) != null -> "account?githubLink=failed"
            exception is GithubLinkRequiredException -> "$OAUTH_FAILURE_REDIRECT?linkRequired=true"
            else -> OAUTH_FAILURE_REDIRECT
        }
        response.sendRedirect("${frontendBaseUrl}/$redirect")
    }
}