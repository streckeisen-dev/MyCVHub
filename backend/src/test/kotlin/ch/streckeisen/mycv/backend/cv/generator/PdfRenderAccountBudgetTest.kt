package ch.streckeisen.mycv.backend.cv.generator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PdfRenderAccountBudgetTest {
    companion object {
        @JvmStatic
        fun clockTimestamp(): OffsetDateTime = OffsetDateTime.now(ZoneOffset.UTC)
    }

    @Test
    fun `concurrent reservations share account budget`() {
        val database = DriverManagerDataSource("jdbc:h2:mem:pdf_budget;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "")
        checkSharedBudget(database)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MYCV_PDF_TEST_POSTGRES_URL", matches = "jdbc:postgresql:.*")
    fun `postgres serializes concurrent reservations from different admission instances`() {
        val database = DriverManagerDataSource(
            System.getenv("MYCV_PDF_TEST_POSTGRES_URL"),
            System.getenv("MYCV_PDF_TEST_POSTGRES_USERNAME"),
            System.getenv("MYCV_PDF_TEST_POSTGRES_PASSWORD")
        )
        checkSharedBudget(database)
    }

    private fun checkSharedBudget(database: DriverManagerDataSource) {
        val schema = "pdf_budget_" + UUID.randomUUID().toString().replace("-", "")
        val admin = JdbcTemplate(database)
        admin.execute("CREATE SCHEMA $schema")
        database.schema = schema

        try {
            val jdbc = JdbcTemplate(database)
            if (database.url!!.startsWith("jdbc:h2:")) {
                jdbc.execute("CREATE ALIAS CLOCK_TIMESTAMP FOR \"${PdfRenderAccountBudgetTest::class.java.name}.clockTimestamp\"")
            }
            jdbc.execute("CREATE TABLE applicant_account_entity (id bigint PRIMARY KEY)")
            ResourceDatabasePopulator(
                ClassPathResource("db/changelog/sql/016_add_pdf_render_account_budget.sql")
            ).execute(database)
            jdbc.update("INSERT INTO applicant_account_entity (id) VALUES (1), (2)")

            val settings = PdfRenderProperties(maxRequestsPerAccount = 1)
            val instances = List(2) { PdfRenderAccountBudget(JdbcTemplate(database), settings) }
            val transactions = TransactionTemplate(JdbcTransactionManager(database)).apply { timeout = 3 }
            val ready = CountDownLatch(instances.size)
            val start = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(instances.size)
            try {
                val results = instances.map { budget ->
                    executor.submit<Long?> {
                        ready.countDown()
                        check(start.await(5, TimeUnit.SECONDS))
                        transactions.execute { budget.reserve(1) }
                    }
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                start.countDown()

                val reservations = results.map { it.get(5, TimeUnit.SECONDS) }
                assertEquals(1, reservations.count { it == null })
                assertTrue(checkNotNull(reservations.filterNotNull().single()) in 1..60)
                assertNull(transactions.execute { instances.first().reserve(2) })
            } finally {
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            }
        } finally {
            database.schema = null
            admin.execute("DROP SCHEMA $schema CASCADE")
        }
    }
}
