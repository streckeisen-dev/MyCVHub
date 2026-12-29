package ch.streckeisen.mycv.backend.account

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.CrudRepository
import java.util.Optional

interface ApplicantAccountRepository : CrudRepository<ApplicantAccountEntity, Long> {
    fun findByUsername(username: String): Optional<ApplicantAccountEntity>

    fun countByIsVerified(isVerified: Boolean): Long

    fun countByIsOAuthUser(isOAuthUser: Boolean): Long

    @Query("SELECT COUNT(a) FROM ApplicantAccountEntity a WHERE a.accountDetails IS NOT NULL AND a.isVerified = false")
    fun countUnverifiedCompleteAccounts(): Long

    @Query("SELECT a FROM ApplicantAccountEntity a LEFT JOIN FETCH a.accountDetails WHERE a.username = :username")
    fun findByUsernameWithDetails(username: String): Optional<ApplicantAccountEntity>

    @Query("SELECT a FROM ApplicantAccountEntity a WHERE a.accountDetails.email = :email")
    fun findByEmail(email: String): Optional<ApplicantAccountEntity>

    fun existsByAccountDetails_EmailIgnoreCase(email: String): Boolean

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM ApplicantAccountEntity a WHERE a.id = :accountId")
    fun findByIdForUpdate(accountId: Long): Optional<ApplicantAccountEntity>

    @Query("SELECT a.isVerified FROM ApplicantAccountEntity a WHERE a.id = :accountId")
    fun isAccountVerified(accountId: Long): Optional<Boolean>

    @Query("SELECT a.accountDetails IS NOT NULL FROM ApplicantAccountEntity a WHERE a.id = :accountId")
    fun hasAccountDetails(accountId: Long): Optional<Boolean>

    @Modifying
    @Query("UPDATE ApplicantAccountEntity a SET a.password = :password WHERE a.id = :accountId")
    fun setPassword(accountId: Long, password: String): Optional<ApplicantAccountEntity>
}
