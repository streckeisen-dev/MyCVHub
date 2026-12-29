package ch.streckeisen.mycv.backend.account.auth.oauth

import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.CrudRepository

interface OauthIntegrationRepository : CrudRepository<OAuthIntegrationEntity, OAuthEntityId> {
    fun existsByAccountIdAndIdType(accountId: Long, type: OAuthType): Boolean

    @Modifying
    @Query(
        value = "INSERT INTO oauth_integration_entity (id, type, account_id) VALUES (:id, :type, :accountId)",
        nativeQuery = true
    )
    fun insert(id: String, type: String, accountId: Long): Int
}
