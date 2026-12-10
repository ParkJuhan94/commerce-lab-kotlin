package com.example.commerce.batch.settlement

import com.example.commerce.settlement.domain.SettlementRepository
import org.springframework.batch.core.configuration.annotation.StepScope
import org.springframework.batch.core.job.Job
import org.springframework.batch.core.job.builder.JobBuilder
import org.springframework.batch.core.job.parameters.DefaultJobParametersValidator
import org.springframework.batch.core.repository.JobRepository
import org.springframework.batch.core.step.Step
import org.springframework.batch.core.step.builder.StepBuilder
import org.springframework.batch.infrastructure.item.ItemWriter
import org.springframework.batch.infrastructure.item.database.JdbcPagingItemReader
import org.springframework.batch.infrastructure.item.database.Order
import org.springframework.batch.infrastructure.item.database.builder.JdbcPagingItemReaderBuilder
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.PlatformTransactionManager
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import javax.sql.DataSource

/**
 * 모의 지급: 파라미터 `payoutDate`(지급일 D). 입금 예정일 ≤ D인 CALCULATED 정산을 PAID로 바꾼다(실제 이체 없음, 지급액 0원도 PAID).
 * 읽은 정산이 PAID로 바뀌어 조건에서 빠져도 다음 페이지를 `id > 마지막 값`으로 읽어 건너뛰는 행이 없다. 다시 돌리면 대상이 없어 그대로다.
 */
@Configuration(proxyBeanMethods = false)
class SettlementPayoutJobConfig(
    private val jobRepository: JobRepository,
    private val transactionManager: PlatformTransactionManager,
) {
    @Bean
    fun settlementPayoutJob(settlementPayoutStep: Step): Job =
        JobBuilder(JOB_NAME, jobRepository)
            .validator(DefaultJobParametersValidator(arrayOf(PARAM_PAYOUT_DATE), arrayOf()))
            .start(settlementPayoutStep)
            .build()

    @Bean
    fun settlementPayoutStep(
        payoutSettlementReader: JdbcPagingItemReader<Long>,
        payoutWriter: ItemWriter<Long>,
        @Value("\${commerce.batch.chunk-size:100}") chunkSize: Int,
    ): Step =
        StepBuilder("settlementPayoutStep", jobRepository)
            .chunk<Long, Long>(chunkSize)
            .transactionManager(transactionManager)
            .reader(payoutSettlementReader)
            .writer(payoutWriter)
            .build()

    @Bean
    @StepScope
    fun payoutSettlementReader(
        dataSource: DataSource,
        @Value("#{jobParameters['$PARAM_PAYOUT_DATE']}") payoutDate: LocalDate,
        @Value("\${commerce.batch.chunk-size:100}") chunkSize: Int,
    ): JdbcPagingItemReader<Long> =
        JdbcPagingItemReaderBuilder<Long>()
            .name("payoutSettlementReader")
            .dataSource(dataSource)
            .selectClause("id")
            .fromClause("settlement")
            .whereClause("status = 'CALCULATED' and payout_date <= :payoutDate")
            .parameterValues(mapOf("payoutDate" to payoutDate))
            .sortKeys(mapOf("id" to Order.ASCENDING))
            .rowMapper { rs, _ -> rs.getLong("id") }
            .pageSize(chunkSize)
            .build()

    @Bean
    fun payoutWriter(settlementRepository: SettlementRepository, clock: Clock): ItemWriter<Long> =
        ItemWriter { chunk ->
            val now = LocalDateTime.now(clock)
            settlementRepository.findAllById(chunk.items).forEach { it.markPaid(now) }
        }

    companion object {
        const val JOB_NAME = "settlementPayoutJob"
        const val PARAM_PAYOUT_DATE = "payoutDate"
    }
}
