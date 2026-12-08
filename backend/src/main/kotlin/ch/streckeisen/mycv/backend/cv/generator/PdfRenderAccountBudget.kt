package ch.streckeisen.mycv.backend.cv.generator

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.OffsetDateTime

@Service
class PdfRenderAccountBudget(
    private val jdbc: JdbcTemplate,
    private val properties: PdfRenderProperties
) {
    @Transactional(timeout = 3)
    fun reserve(accountId: Long): Long? {
        // The applicant row serializes reservations, including creation of the first budget row.
        val accounts = jdbc.queryForList(
            "SELECT id FROM applicant_account_entity WHERE id = ? FOR UPDATE", Long::class.java, accountId
        )
        if (accounts.isEmpty()) {
            throw AccessDeniedException("Applicant account unavailable")
        }

        val now = checkNotNull(jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime::class.java))
        val window = jdbc.query(
            "SELECT reset_at, request_count FROM pdf_render_account_budget WHERE account_id = ?",
            { row, _ -> Window(row.getObject("reset_at", OffsetDateTime::class.java), row.getInt("request_count")) },
            accountId
        ).singleOrNull()
        when {
            window == null -> {
                jdbc.update(
                    "INSERT INTO pdf_render_account_budget (account_id, reset_at, request_count) VALUES (?, ?, 1)",
                    accountId, now.plus(properties.accountWindow)
                )
            }
            !now.isBefore(window.resetAt) -> {
                jdbc.update(
                    "UPDATE pdf_render_account_budget SET reset_at = ?, request_count = 1 WHERE account_id = ?",
                    now.plus(properties.accountWindow), accountId
                )
            }
            window.requestCount < properties.maxRequestsPerAccount -> {
                jdbc.update(
                    "UPDATE pdf_render_account_budget SET request_count = request_count + 1 WHERE account_id = ?",
                    accountId
                )
            }
            else -> {
                val remaining = Duration.between(now, window.resetAt)
                return remaining.toSeconds() + if (remaining.nano == 0) 0 else 1
            }
        }
        return null
    }

    private data class Window(val resetAt: OffsetDateTime, val requestCount: Int)
}
