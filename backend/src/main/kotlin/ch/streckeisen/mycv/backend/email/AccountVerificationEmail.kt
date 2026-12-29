package ch.streckeisen.mycv.backend.email

internal class AccountVerificationEmail(
    val accountId: Long,
    val username: String,
    val address: String,
    val token: String
)
