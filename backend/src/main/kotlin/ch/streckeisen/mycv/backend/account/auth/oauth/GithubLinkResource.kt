package ch.streckeisen.mycv.backend.account.auth.oauth

import ch.streckeisen.mycv.backend.account.AccountStatus
import ch.streckeisen.mycv.backend.security.annotations.RequiresAccountStatus
import ch.streckeisen.mycv.backend.security.getMyCvPrincipal
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.ResponseEntity
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

internal const val LINK_ACCOUNT_ATTRIBUTE = "mycvGithubLinkAccount"

@RestController
@RequestMapping("/api/oauth/github/link")
@RequiresAccountStatus(AccountStatus.VERIFIED)
class GithubLinkResource(
    registrations: ClientRegistrationRepository,
    private val authorizationRequests: OAuth2AuthorizationRequestCookieRepository,
    private val links: GithubLinkService
) {
    private val resolver = DefaultOAuth2AuthorizationRequestResolver(registrations, "/api/auth/oauth2/authorization")

    @PostMapping(headers = ["X-Requested-With=XMLHttpRequest"])
    fun start(request: HttpServletRequest, response: HttpServletResponse): GithubLinkStart {
        val authorization = checkNotNull(resolver.resolve(request, "github"))
        val link = OAuth2AuthorizationRequest.from(authorization)
            .attributes { it[LINK_ACCOUNT_ATTRIBUTE] = accountId() }
            .build()
        authorizationRequests.saveAuthorizationRequest(link, request, response)
        return GithubLinkStart(link.authorizationRequestUri)
    }

    @GetMapping("/{confirmationId}")
    fun preview(@PathVariable confirmationId: UUID): GithubLinkPreview =
        GithubLinkPreview(links.preview(accountId(), confirmationId))

    @PostMapping("/{confirmationId}", headers = ["X-Requested-With=XMLHttpRequest"])
    fun confirm(@PathVariable confirmationId: UUID): ResponseEntity<Unit> {
        links.confirm(accountId(), confirmationId)
        return ResponseEntity.noContent().build()
    }

    @DeleteMapping("/{confirmationId}", headers = ["X-Requested-With=XMLHttpRequest"])
    fun cancel(@PathVariable confirmationId: UUID): ResponseEntity<Unit> {
        links.cancel(accountId(), confirmationId)
        return ResponseEntity.noContent().build()
    }

    private fun accountId(): Long = SecurityContextHolder.getContext().getMyCvPrincipal().id
}

data class GithubLinkStart(val authorizationUrl: String)
data class GithubLinkPreview(val githubLogin: String)
