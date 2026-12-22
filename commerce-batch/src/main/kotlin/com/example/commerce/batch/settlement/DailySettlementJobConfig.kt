package com.example.commerce.batch.settlement

import org.springframework.batch.core.configuration.annotation.StepScope
import org.springframework.batch.core.job.Job
import org.springframework.batch.core.job.builder.JobBuilder
import org.springframework.batch.core.job.parameters.DefaultJobParametersValidator
import org.springframework.batch.core.repository.JobRepository
import org.springframework.batch.core.step.Step
import org.springframework.batch.core.step.builder.StepBuilder
import org.springframework.batch.core.step.tasklet.Tasklet
import org.springframework.batch.infrastructure.item.ItemProcessor
import org.springframework.batch.infrastructure.item.ItemWriter
import org.springframework.batch.infrastructure.item.database.JdbcPagingItemReader
import org.springframework.batch.infrastructure.item.database.Order
import org.springframework.batch.infrastructure.item.database.builder.JdbcPagingItemReaderBuilder
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.LocalDate
import javax.sql.DataSource

/**
 * 일 정산: 파라미터 `settlementDate`(정산일 D). 정산 가능일 ≤ D − 1이면서 아직 정산 안 된 원장을 판매자별로 묶는다.
 *
 * 1. `dailySettlementStep` (chunk = 판매자)
 *    - Reader: 대상 판매자 id(`JdbcPagingItemReader`, 정렬 키 `seller_id`). 다음 페이지를 `seller_id > 마지막 값`으로 읽어 OFFSET이 없고,
 *      읽은 위치가 ExecutionContext에 남아 restart 때 이어서 읽는다
 *    - Processor: 그 판매자의 원장과 이월로 [com.example.commerce.settlement.domain.Settlement] 계산(불변식은 도메인이 검사). 이미 정산된 판매자는 건너뜀
 *    - Writer: 정산 저장, 원장 `settlement_id` 표시, 이월 소멸·생성
 * 2. `settlementReconciliationStep`: 정산 합계와 원장 합계 대사. 어긋나면 실패
 */
@Configuration(proxyBeanMethods = false)
class DailySettlementJobConfig(
    private val jobRepository: JobRepository,
    private val transactionManager: PlatformTransactionManager,
) {
    @Bean
    fun dailySettlementJob(dailySettlementStep: Step, settlementReconciliationStep: Step): Job =
        JobBuilder(JOB_NAME, jobRepository)
            .validator(DefaultJobParametersValidator(arrayOf(PARAM_SETTLEMENT_DATE), arrayOf()))
            .start(dailySettlementStep)
            .next(settlementReconciliationStep)
            .build()

    @Bean
    fun dailySettlementStep(
        settlementSellerReader: JdbcPagingItemReader<Long>,
        sellerSettlementProcessor: ItemProcessor<Long, SellerSettlement>,
        sellerSettlementWriter: ItemWriter<SellerSettlement>,
        @Value("\${commerce.batch.chunk-size:100}") chunkSize: Int,
    ): Step =
        StepBuilder("dailySettlementStep", jobRepository)
            .chunk<Long, SellerSettlement>(chunkSize)
            .transactionManager(transactionManager)
            .reader(settlementSellerReader)
            .processor(sellerSettlementProcessor)
            .writer(sellerSettlementWriter)
            .build()

    @Bean
    @StepScope
    fun settlementSellerReader(
        dataSource: DataSource,
        @Value("#{jobParameters['$PARAM_SETTLEMENT_DATE']}") settlementDate: LocalDate,
        @Value("\${commerce.batch.chunk-size:100}") chunkSize: Int,
    ): JdbcPagingItemReader<Long> =
        JdbcPagingItemReaderBuilder<Long>()
            .name("settlementSellerReader")
            .dataSource(dataSource)
            .selectClause("distinct seller_id")
            .fromClause("settlement_ledger_entry")
            // 인덱스 idx_ledger_settlement_seller(settlement_id, seller_id, settleable_date): 미정산 원장을 판매자 순서로 읽다 멈춘다(정렬·임시 테이블 없음)
            .whereClause("settleable_date <= :cutoff and settlement_id is null")
            .parameterValues(mapOf("cutoff" to settlementDate.minusDays(1)))
            .sortKeys(mapOf("seller_id" to Order.ASCENDING))
            .rowMapper { rs, _ -> rs.getLong("seller_id") }
            .pageSize(chunkSize)
            .build()

    @Bean
    @StepScope
    fun sellerSettlementProcessor(
        service: DailySettlementService,
        @Value("#{jobParameters['$PARAM_SETTLEMENT_DATE']}") settlementDate: LocalDate,
    ): ItemProcessor<Long, SellerSettlement> = ItemProcessor { sellerId -> service.calculate(sellerId, settlementDate) }

    @Bean
    fun sellerSettlementWriter(service: DailySettlementService): ItemWriter<SellerSettlement> =
        ItemWriter { chunk -> service.save(chunk.items) }

    @Bean
    fun settlementReconciliationStep(settlementReconciliationTasklet: Tasklet): Step =
        StepBuilder("settlementReconciliationStep", jobRepository)
            .tasklet(settlementReconciliationTasklet, transactionManager)
            .build()

    /** 반환 타입을 인터페이스로 둔다: StepScope 프록시가 Kotlin final 클래스를 상속할 수 없어서 */
    @Bean
    @StepScope
    fun settlementReconciliationTasklet(
        jdbcTemplate: JdbcTemplate,
        @Value("#{jobParameters['$PARAM_SETTLEMENT_DATE']}") settlementDate: LocalDate,
    ): Tasklet = SettlementReconciliationTasklet(jdbcTemplate, settlementDate)

    companion object {
        const val JOB_NAME = "dailySettlementJob"
        const val PARAM_SETTLEMENT_DATE = "settlementDate"
    }
}
