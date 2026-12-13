package ch.streckeisen.mycv.backend.cv.generator

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.time.Duration

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PdfRenderProperties::class)
class PdfRenderConfiguration

@ConfigurationProperties("my-cv.pdf-render")
data class PdfRenderProperties(
    val maxConcurrentPerReplica: Int = 2,
    val maxRequestsPerAccount: Int = 10,
    val accountWindow: Duration = Duration.ofMinutes(1),
    val timeout: Duration = Duration.ofSeconds(30),
    val killGrace: Duration = Duration.ofSeconds(1),
    val maxOutputBytes: Int = 8 * 1024 * 1024,
    val maxStagedInputBytes: Long = 16 * 1024 * 1024
) {
    init {
        require(maxConcurrentPerReplica > 0) { "PDF concurrency must be positive" }
        require(maxRequestsPerAccount > 0) { "PDF request budget must be positive" }
        require(accountWindow >= Duration.ofSeconds(1)) { "PDF account window must be at least one second" }
        require(timeout >= Duration.ofMillis(1)) { "PDF timeout must be positive" }
        require(killGrace >= Duration.ofMillis(1)) { "PDF kill grace period must be positive" }
        require(maxStagedInputBytes > 0) { "PDF staged input limit must be positive" }
        require(maxOutputBytes in 1 until Int.MAX_VALUE) { "PDF output limit must be positive and fit in memory" }
    }
}
