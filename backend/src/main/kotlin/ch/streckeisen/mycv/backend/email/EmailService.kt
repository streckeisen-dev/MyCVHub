package ch.streckeisen.mycv.backend.email

import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Value
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import org.springframework.stereotype.Service
import org.springframework.transaction.event.TransactionalEventListener

private val logger = KotlinLogging.logger { }

@Service
class EmailService(
    private val mailSender: JavaMailSender,
    private val emailTemplateService: EmailTemplateService,
    meterRegistry: MeterRegistry,
    @param:Value($$"${spring.mail.username}")
    private val senderEmail: String
) {
    private val issuedCounter = meterRegistry.counter("mycv.account.verification.issued")
    private val deliveryFailureCounter = meterRegistry.counter("mycv.account.verification.delivery_failure")

    @TransactionalEventListener
    internal fun sendAccountVerificationEmail(email: AccountVerificationEmail) {
        issuedCounter.increment()
        try {
            val body = emailTemplateService.renderAccountVerification(email).getOrThrow()
            val message = mailSender.createMimeMessage()
            val helper = MimeMessageHelper(message, true)
            helper.setFrom(senderEmail)
            helper.setTo(email.address)
            helper.setSubject("MyCVHub: Verify your email address")
            helper.setText(body, true)
            mailSender.send(message)
            logger.info { "Sent account verification email" }
        } catch (_: Exception) {
            deliveryFailureCounter.increment()
            logger.warn { "[Account ${email.accountId}] Verification email delivery failed" }
        }
    }
}
