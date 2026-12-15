package com.example.commerce.batch.settlement

import org.springframework.batch.core.configuration.annotation.StepScope
import org.springframework.batch.core.job.Job
import org.springframework.batch.core.job.builder.JobBuilder
import org.springframework.batch.core.job.parameters.DefaultJobParametersValidator
import org.springframework.batch.core.partition.Partitioner
import org.springframework.batch.core.repository.JobRepository
import org.springframework.batch.core.step.Step
import org.springframework.batch.core.step.builder.StepBuilder
import org.springframework.batch.infrastructure.item.ItemProcessor
import org.springframework.batch.infrastructure.item.ItemWriter
import org.springframework.batch.infrastructure.item.database.JdbcPagingItemReader
import org.springframework.batch.infrastructure.item.database.Order
import org.springframework.batch.infrastructure.item.database.builder.JdbcPagingItemReaderBuilder
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.task.SimpleAsyncTaskExecutor
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.LocalDate
import javax.sql.DataSource

/**
 * 파티션 일 정산 Job: `dailySettlementJob`의 정산 Step을 판매자 범위로 나눠 스레드마다 하나씩 돌린다(로컬 파티셔닝).
 * Processor·Writer는 `dailySettlementJob`과 같은 빈이고, 워커 Reader만 파티션 범위 조건이 붙는다. 대사 Step도 같은 빈.
 *
 * 파라미터: `settlementDate`(필수), `gridSize`(파티션 수, 기본 4), `partitioner`([SellerPartitionMethod], 기본 LEDGER_COUNT).
 * 파티션마다 커넥션을 하나씩 쓰므로 Hikari 풀은 파티션 수 + 메타 테이블 갱신분보다 커야 한다.
 *
 * restart: 파티션마다 Step 실행이 따로 남아, 실패한 파티션만 그 Reader가 저장한 위치부터 다시 돈다.
 */
@Configuration(proxyBeanMethods = false)
class DailySettlementPartitionedJobConfig(
    private val jobRepository: JobRepository,
    private val transactionManager: PlatformTransactionManager,
) {
    @Bean
    fun dailySettlementPartitionedJob(dailySettlementManagerStep: Step, settlementReconciliationStep: Step): Job =
        JobBuilder(JOB_NAME, jobRepository)
            .validator(
                DefaultJobParametersValidator(
                    arrayOf(DailySettlementJobConfig.PARAM_SETTLEMENT_DATE),
                    arrayOf(PARAM_GRID_SIZE, PARAM_PARTITIONER, "run"),
                ),
            )
            .start(dailySettlementManagerStep)
            .next(settlementReconciliationStep)
            .build()

    @Bean
    fun dailySettlementManagerStep(sellerRangePartitioner: Partitioner, dailySettlementWorkerStep: Step): Step =
        StepBuilder("dailySettlementManagerStep", jobRepository)
            .partitioner("dailySettlementWorkerStep", sellerRangePartitioner)
            .step(dailySettlementWorkerStep)
            // 파티션 수는 Partitioner가 Job 파라미터로 정하고, 파티션마다 스레드 하나
            .taskExecutor(SimpleAsyncTaskExecutor("settlement-partition-"))
            .build()

    @Bean
    fun dailySettlementWorkerStep(
        partitionedSettlementSellerReader: JdbcPagingItemReader<Long>,
        sellerSettlementProcessor: ItemProcessor<Long, SellerSettlement>,
        sellerSettlementWriter: ItemWriter<SellerSettlement>,
        @Value("\${commerce.batch.chunk-size:100}") chunkSize: Int,
    ): Step =
        StepBuilder("dailySettlementWorkerStep", jobRepository)
            .chunk<Long, SellerSettlement>(chunkSize)
            .transactionManager(transactionManager)
            .reader(partitionedSettlementSellerReader)
            .processor(sellerSettlementProcessor)
            .writer(sellerSettlementWriter)
            .build()

    /** 반환 타입을 인터페이스로 둔다: StepScope 프록시가 Kotlin final 클래스를 상속할 수 없어서 */
    @Bean
    @StepScope
    fun sellerRangePartitioner(
        jdbcTemplate: JdbcTemplate,
        @Value("#{jobParameters['${DailySettlementJobConfig.PARAM_SETTLEMENT_DATE}']}") settlementDate: LocalDate,
        @Value("#{jobParameters['$PARAM_GRID_SIZE'] ?: 4}") gridSize: Long,
        @Value("#{jobParameters['$PARAM_PARTITIONER'] ?: 'LEDGER_COUNT'}") method: String,
    ): Partitioner = SellerRangePartitioner(jdbcTemplate, settlementDate, SellerPartitionMethod.valueOf(method), gridSize.toInt())

    @Bean
    @StepScope
    fun partitionedSettlementSellerReader(
        dataSource: DataSource,
        @Value("#{jobParameters['${DailySettlementJobConfig.PARAM_SETTLEMENT_DATE}']}") settlementDate: LocalDate,
        @Value("#{stepExecutionContext['${SellerRangePartitioner.MIN_SELLER_ID}']}") minSellerId: Long,
        @Value("#{stepExecutionContext['${SellerRangePartitioner.MAX_SELLER_ID}']}") maxSellerId: Long,
        @Value("\${commerce.batch.chunk-size:100}") chunkSize: Int,
    ): JdbcPagingItemReader<Long> =
        JdbcPagingItemReaderBuilder<Long>()
            .name("partitionedSettlementSellerReader")
            .dataSource(dataSource)
            .selectClause("distinct seller_id")
            .fromClause("settlement_ledger_entry")
            .whereClause("settleable_date <= :cutoff and settlement_id is null and seller_id between :minSellerId and :maxSellerId")
            .parameterValues(mapOf("cutoff" to settlementDate.minusDays(1), "minSellerId" to minSellerId, "maxSellerId" to maxSellerId))
            .sortKeys(mapOf("seller_id" to Order.ASCENDING))
            .rowMapper { rs, _ -> rs.getLong("seller_id") }
            .pageSize(chunkSize)
            .build()

    companion object {
        const val JOB_NAME = "dailySettlementPartitionedJob"
        const val PARAM_GRID_SIZE = "gridSize"
        const val PARAM_PARTITIONER = "partitioner"
    }
}
