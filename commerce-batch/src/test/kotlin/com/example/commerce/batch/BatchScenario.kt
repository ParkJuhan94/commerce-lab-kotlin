package com.example.commerce.batch

import com.example.commerce.batch.order.PurchaseAutoConfirmJobConfig
import com.example.commerce.batch.settlement.DailySettlementJobConfig
import com.example.commerce.batch.settlement.DailySettlementPartitionedJobConfig
import com.example.commerce.batch.settlement.DailySettlementSqlJobConfig
import com.example.commerce.batch.settlement.DailySettlementService
import com.example.commerce.batch.settlement.LedgerMarking
import com.example.commerce.batch.settlement.SellerPartitionMethod
import com.example.commerce.batch.settlement.SellerSettlement
import com.example.commerce.batch.settlement.SettlementPayoutJobConfig
import com.example.commerce.order.OrderFixtures
import com.example.commerce.order.application.OrderService
import com.example.commerce.order.application.PlaceOrderCommand
import com.example.commerce.order.domain.Order
import com.example.commerce.outbox.OutboxRelay
import com.example.commerce.settlement.domain.LedgerEntryRepository
import com.example.commerce.settlement.domain.SellerCarryOverRepository
import com.example.commerce.settlement.domain.SettlementRepository
import io.kotest.matchers.shouldBe
import org.springframework.batch.core.job.Job
import org.springframework.batch.core.job.JobExecution
import org.springframework.batch.core.job.parameters.JobParametersBuilder
import org.springframework.batch.core.launch.JobOperator
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/**
 * 배치 테스트 도구: Job 실행, 주문 장면, 릴레이, DB 비우기.
 * Job은 판매자 전체를 처리하므로 테스트마다 업무 테이블을 비운다(Testcontainers 전용 DB라서 TRUNCATE해도 된다).
 * 같은 날짜로 Job을 다시 돌리는 장면이 많아 실행마다 `run` 파라미터를 바꿔 새 JobInstance로 띄운다.
 */
@Component
class BatchScenario(
    private val jobOperator: JobOperator,
    @Qualifier(PurchaseAutoConfirmJobConfig.JOB_NAME) private val autoConfirmJob: Job,
    @Qualifier(DailySettlementJobConfig.JOB_NAME) private val settlementJob: Job,
    @Qualifier(DailySettlementSqlJobConfig.JOB_NAME) private val settlementSqlJob: Job,
    @Qualifier(DailySettlementPartitionedJobConfig.JOB_NAME) private val settlementPartitionedJob: Job,
    @Qualifier(SettlementPayoutJobConfig.JOB_NAME) private val payoutJob: Job,
    private val orderService: OrderService,
    private val fixtures: OrderFixtures,
    private val relay: OutboxRelay,
    private val dataSource: DataSource,
) {
    private val runId = AtomicLong()
    private val nextUserId = AtomicLong()

    fun autoConfirm(date: LocalDate): JobExecution = launch(autoConfirmJob, PurchaseAutoConfirmJobConfig.PARAM_CONFIRM_DATE, date)

    fun settle(date: LocalDate, run: Long = runId.incrementAndGet()): JobExecution =
        launch(settlementJob, DailySettlementJobConfig.PARAM_SETTLEMENT_DATE, date, run)

    /** 대조용 SQL 집계 Job */
    fun settleSql(date: LocalDate): JobExecution = launch(settlementSqlJob, DailySettlementJobConfig.PARAM_SETTLEMENT_DATE, date)

    fun settlePartitioned(date: LocalDate, gridSize: Int, method: SellerPartitionMethod): JobExecution =
        jobOperator.start(
            settlementPartitionedJob,
            JobParametersBuilder()
                .addLocalDate(DailySettlementJobConfig.PARAM_SETTLEMENT_DATE, date)
                .addLong(DailySettlementPartitionedJobConfig.PARAM_GRID_SIZE, gridSize.toLong())
                .addString(DailySettlementPartitionedJobConfig.PARAM_PARTITIONER, method.name)
                .addLong("run", runId.incrementAndGet())
                .toJobParameters(),
        )

    fun payout(date: LocalDate): JobExecution = launch(payoutJob, SettlementPayoutJobConfig.PARAM_PAYOUT_DATE, date)

    fun restart(execution: JobExecution): JobExecution = jobOperator.restart(execution)

    private fun launch(job: Job, key: String, date: LocalDate, run: Long = runId.incrementAndGet()): JobExecution =
        jobOperator.start(job, JobParametersBuilder().addLocalDate(key, date).addLong("run", run).toJobParameters())

    fun scene(): OrderFixtures.Scene = fixtures.scene()

    /** 판매자 A 30,000×q1(A 부담 3,000 쿠폰) + A 10,000×q2 + B 20,000×q3, 장바구니 10% 최대 5,000. 결제까지 한다 */
    fun placeAndPay(scene: OrderFixtures.Scene, q1: Int = 1, q2: Int = 2, q3: Int = 3): Order {
        val userId = nextUserId.incrementAndGet()
        val order = orderService.place(
            PlaceOrderCommand(
                userId = userId,
                lines = listOf(
                    PlaceOrderCommand.Line(scene.productA1, q1, fixtures.issue(scene.sellerCoupon, userId)),
                    PlaceOrderCommand.Line(scene.productA2, q2),
                    PlaceOrderCommand.Line(scene.productB, q3),
                ),
                cartCouponIssueId = fixtures.issue(scene.cartCoupon, userId),
            ),
        )
        return orderService.pay(order.id!!, userId, order.paymentAmount)
    }

    fun relayAll() {
        val result = relay.relayOnce()
        result.lockAcquired shouldBe true
        result.failedEventId shouldBe null
    }

    /** Spring Batch 메타 테이블(BATCH_*)만 남기고 업무 테이블을 비운다 */
    fun cleanDatabase() {
        dataSource.connection.use { connection ->
            val tables = connection.createStatement().use { statement ->
                statement.executeQuery(
                    "select table_name from information_schema.tables where table_schema = database() and upper(table_name) not like 'BATCH\\_%'",
                ).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
            connection.createStatement().use { statement ->
                statement.execute("set foreign_key_checks = 0")
                tables.forEach { statement.execute("truncate table `$it`") }
                statement.execute("set foreign_key_checks = 1")
            }
        }
    }
}

/** restart 장면용: [failOnce]에 넣은 판매자를 처음 한 번 계산할 때 실패시킨다 */
@Component
@Primary
class FailOnceDailySettlementService(
    ledgerEntryRepository: LedgerEntryRepository,
    settlementRepository: SettlementRepository,
    carryOverRepository: SellerCarryOverRepository,
    clock: Clock,
    @Value("\${commerce.settlement.payout-business-days:2}") payoutBusinessDays: Int,
    @Value("\${commerce.batch.ledger-marking:ENTITY}") ledgerMarking: LedgerMarking,
) : DailySettlementService(ledgerEntryRepository, settlementRepository, carryOverRepository, clock, payoutBusinessDays, ledgerMarking) {
    val failOnce: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    override fun calculate(sellerId: Long, settlementDate: LocalDate): SellerSettlement? {
        if (failOnce.remove(sellerId)) throw IllegalStateException("테스트가 주입한 실패: 판매자 $sellerId")
        return super.calculate(sellerId, settlementDate)
    }
}
