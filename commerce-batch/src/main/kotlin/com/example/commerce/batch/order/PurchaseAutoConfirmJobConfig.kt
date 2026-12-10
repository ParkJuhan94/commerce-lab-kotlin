package com.example.commerce.batch.order

import com.example.commerce.order.application.OrderService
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
import java.time.LocalDate
import java.time.LocalDateTime
import javax.sql.DataSource

/**
 * 구매확정 자동화: 결제일 + N일(기본 7일)이 된 주문의 미확정 항목을 확정한다. 파라미터 `confirmDate`(실행일 D).
 *
 * - 기준: 결제일 ≤ D − N, 즉 `paid_at < (D − N + 1)일 0시`. 12/1 결제는 12/8 Job이 확정한다
 * - chunk = 주문. Reader는 대상 주문 id를 `id` 순서로 읽고(다음 페이지는 `id > 마지막 값`), Writer가 주문마다
 *   [OrderService.autoConfirm]을 부른다. 주문 행 락을 잡고 다시 확인하므로 그사이 사용자가 확정·환불해도 한 번만 확정된다
 * - 확정 결과(`ITEM_CONFIRMED`)는 같은 트랜잭션에서 아웃박스에 남고, api의 릴레이가 원장 정산 가능일을 채운다
 * - 다시 돌려도 이미 확정한 항목은 대상이 아니라 그대로다
 */
@Configuration(proxyBeanMethods = false)
class PurchaseAutoConfirmJobConfig(
    private val jobRepository: JobRepository,
    private val transactionManager: PlatformTransactionManager,
) {
    @Bean
    fun purchaseAutoConfirmJob(purchaseAutoConfirmStep: Step): Job =
        JobBuilder(JOB_NAME, jobRepository)
            .validator(DefaultJobParametersValidator(arrayOf(PARAM_CONFIRM_DATE), arrayOf()))
            .start(purchaseAutoConfirmStep)
            .build()

    @Bean
    fun purchaseAutoConfirmStep(
        autoConfirmOrderReader: JdbcPagingItemReader<Long>,
        autoConfirmWriter: ItemWriter<Long>,
        @Value("\${commerce.batch.chunk-size:100}") chunkSize: Int,
    ): Step =
        StepBuilder("purchaseAutoConfirmStep", jobRepository)
            .chunk<Long, Long>(chunkSize)
            .transactionManager(transactionManager)
            .reader(autoConfirmOrderReader)
            .writer(autoConfirmWriter)
            .build()

    @Bean
    @StepScope
    fun autoConfirmOrderReader(
        dataSource: DataSource,
        @Value("#{jobParameters['$PARAM_CONFIRM_DATE']}") confirmDate: LocalDate,
        @Value("\${commerce.order.auto-confirm-days:7}") autoConfirmDays: Long,
        @Value("\${commerce.batch.chunk-size:100}") chunkSize: Int,
    ): JdbcPagingItemReader<Long> =
        JdbcPagingItemReaderBuilder<Long>()
            .name("autoConfirmOrderReader")
            .dataSource(dataSource)
            .selectClause("id")
            .fromClause("orders")
            .whereClause(
                """
                status = 'PAID' and paid_at < :paidBefore
                and exists (select 1 from order_item i where i.order_id = orders.id and i.confirmed_at is null and i.refunded_quantity < i.quantity)
                """.trimIndent(),
            )
            .parameterValues(mapOf("paidBefore" to paidBefore(confirmDate, autoConfirmDays)))
            .sortKeys(mapOf("id" to Order.ASCENDING))
            .rowMapper { rs, _ -> rs.getLong("id") }
            .pageSize(chunkSize)
            .build()

    @Bean
    @StepScope
    fun autoConfirmWriter(
        orderService: OrderService,
        @Value("#{jobParameters['$PARAM_CONFIRM_DATE']}") confirmDate: LocalDate,
        @Value("\${commerce.order.auto-confirm-days:7}") autoConfirmDays: Long,
    ): ItemWriter<Long> {
        val paidBefore = paidBefore(confirmDate, autoConfirmDays)
        return ItemWriter { chunk -> chunk.items.forEach { orderService.autoConfirm(it, paidBefore) } }
    }

    companion object {
        const val JOB_NAME = "purchaseAutoConfirmJob"
        const val PARAM_CONFIRM_DATE = "confirmDate"

        /** 결제일 ≤ D − N ⇔ 결제 시각 < (D − N + 1)일 0시. 끝을 23:59:59.999…로 잡으면 DATETIME(6)에서 다음 날로 반올림될 수 있어 미만으로 비교한다 */
        fun paidBefore(confirmDate: LocalDate, autoConfirmDays: Long): LocalDateTime =
            confirmDate.minusDays(autoConfirmDays - 1).atStartOfDay()
    }
}
