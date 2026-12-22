package com.example.commerce.batch

import com.example.commerce.MutableClock
import com.example.commerce.MutableClockConfig
import com.example.commerce.MySqlTestcontainersConfig
import com.example.commerce.batch.settlement.SellerPartitionMethod
import com.example.commerce.order.application.OrderService
import com.example.commerce.order.domain.Order
import com.example.commerce.order.domain.OrderEventType
import com.example.commerce.settlement.domain.LedgerEntryRepository
import com.example.commerce.settlement.domain.SellerCarryOverRepository
import com.example.commerce.settlement.domain.Settlement
import com.example.commerce.settlement.domain.SettlementRepository
import com.example.commerce.settlement.domain.SettlementStatus
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.springframework.batch.core.BatchStatus
import org.springframework.batch.core.job.JobExecution
import org.springframework.batch.core.step.StepExecution
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.random.Random

private fun date(d: Int): LocalDate = LocalDate.of(2026, 12, d)

/** 사용자 행동(결제·환불·확정)은 그날 10시, Job은 그날 0시 30분 */
private fun day(d: Int): LocalDateTime = date(d).atTime(10, 0)
private fun night(d: Int): LocalDateTime = date(d).atTime(0, 30)

private fun JobExecution.step(name: String): StepExecution = stepExecutions.single { it.stepName == name }

/**
 * 주문 → 아웃박스 → 릴레이 → 원장 → 자동확정·일 정산·대사·지급 Job을 MySQL 위에서 끝까지 태운다.
 * chunk 크기는 2(restart 장면에서 첫 chunk만 커밋되게).
 */
@ApplyExtension(SpringExtension::class)
@SpringBootTest(
    properties = [
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.batch.job.enabled=false",
        "commerce.batch.chunk-size=2",
    ],
)
@Import(MySqlTestcontainersConfig::class, MutableClockConfig::class)
open class SettlementBatchIntegrationTest(
    @Autowired private val scenario: BatchScenario,
    @Autowired private val orderService: OrderService,
    @Autowired private val settlementRepository: SettlementRepository,
    @Autowired private val carryOverRepository: SellerCarryOverRepository,
    @Autowired private val ledgerEntryRepository: LedgerEntryRepository,
    @Autowired private val failingService: FailOnceDailySettlementService,
    @Autowired private val clock: MutableClock,
    @Autowired private val jdbcTemplate: JdbcTemplate,
) : FunSpec({
    beforeTest {
        scenario.cleanDatabase()
        failingService.failOnce.clear()
    }

    fun Order.itemIds(): List<Long> = items.map { it.id!! }

    fun confirmAll(order: Order) = order.itemIds().forEach { orderService.confirm(order.id!!, it, order.userId) }

    fun settlementOf(sellerId: Long, d: Int): Settlement =
        settlementRepository.findBySettlementDate(date(d)).single { it.sellerId == sellerId }

    fun confirmedEventCount(): Int =
        jdbcTemplate.queryForObject("select count(*) from outbox_event where event_type = ?", Int::class.java, OrderEventType.ITEM_CONFIRMED.name)!!

    fun confirmedAt(orderId: Long): List<LocalDateTime?> =
        jdbcTemplate.query("select confirmed_at from order_item where order_id = ? order by id", { rs, _ -> rs.getObject(1, LocalDateTime::class.java) }, orderId)

    /** 판매자 A 43,110원(27,000 − 1,890 + 20,000 − 2,000), B 54,000원(60,000 − 6,000)이 12/3 정산에 잡히는 기본 장면 */
    fun paidOn1ConfirmedOn2(): Pair<Order, com.example.commerce.order.OrderFixtures.Scene> {
        val scene = scenario.scene()
        clock.set(day(1))
        val order = scenario.placeAndPay(scene)
        clock.set(day(2))
        confirmAll(order)
        scenario.relayAll()
        return order to scene
    }

    test("자동확정 Job은 결제일 + 7일에 미확정 항목만 확정하고, 릴레이가 원장 정산 가능일을 채운다") {
        val scene = scenario.scene()
        clock.set(day(1))
        val first = scenario.placeAndPay(scene)
        clock.set(day(2))
        val second = scenario.placeAndPay(scene)
        val (a1, a2, b) = first.itemIds()
        clock.set(day(3))
        orderService.confirm(first.id!!, a1, first.userId) // 수동 확정
        orderService.refund(first.id!!, a2, first.userId, 2) // 전부 환불

        clock.set(night(7))
        scenario.autoConfirm(date(7)).status shouldBe BatchStatus.COMPLETED
        confirmedEventCount() shouldBe 1 // 12/1 결제는 12/8부터

        clock.set(night(8))
        scenario.autoConfirm(date(8)).status shouldBe BatchStatus.COMPLETED
        confirmedAt(first.id!!) shouldBe listOf(day(3), null, night(8)) // 확정한 항목·전부 환불 항목은 그대로
        confirmedAt(second.id!!) shouldBe listOf(null, null, null) // 12/2 결제는 아직
        scenario.relayAll()
        ledgerEntryRepository.findByOrderItemIdOrderByIdAsc(b).map { it.settleableDate } shouldBe listOf(date(8))

        scenario.autoConfirm(date(8)).status shouldBe BatchStatus.COMPLETED // 같은 날 다시 돌려도
        confirmedEventCount() shouldBe 2

        clock.set(night(9))
        scenario.autoConfirm(date(9))
        confirmedAt(second.id!!) shouldBe List(3) { night(9) }
        confirmedEventCount() shouldBe 5
    }

    test("일 정산 Job은 정산 가능일 ≤ D−1 원장을 판매자별로 묶고, 다시 돌려도 정산이 늘지 않으며, 늦게 들어온 원장은 다음 날 잡는다") {
        val (_, scene) = paidOn1ConfirmedOn2()
        // 릴레이가 밀린 주문: 12/1 결제·12/2 B 항목 확정이 정산 Job 뒤에야 원장에 쌓인다
        clock.set(day(1))
        val late = scenario.placeAndPay(scene)
        clock.set(day(2))
        orderService.confirm(late.id!!, late.itemIds()[2], late.userId)

        scenario.settle(date(2)).status shouldBe BatchStatus.COMPLETED
        settlementRepository.count() shouldBe 0 // 12/2 확정분은 12/3 정산부터

        val run = scenario.settle(date(3))
        run.status shouldBe BatchStatus.COMPLETED
        settlementOf(scene.sellerA, 3).run {
            saleAmount shouldBe 47_000
            commissionAmount shouldBe 3_890
            entryCount shouldBe 2
            payoutAmount shouldBe 43_110
            payoutDate shouldBe date(7) // 목 → 금(1) → 월(2)
            status shouldBe SettlementStatus.CALCULATED
        }
        settlementOf(scene.sellerB, 3).payoutAmount shouldBe 54_000
        ledgerEntryRepository.findAll().all { it.settlementId != null } shouldBe true
        run.step("settlementReconciliationStep").executionContext.run {
            getInt("settlementCount") shouldBe 2
            getInt("mismatchCount") shouldBe 0
        }

        // 같은 날 다시: 묶인 원장은 다시 읽지 않는다
        scenario.settle(date(3)).step("dailySettlementStep").readCount shouldBe 0
        settlementRepository.count() shouldBe 2

        // 밀린 원장이 쌓이면(정산 가능일 12/2) 12/3을 다시 돌려도 B는 이미 정산돼 건너뛰고, 12/4 정산이 잡는다
        scenario.relayAll()
        scenario.settle(date(3)).step("dailySettlementStep").run {
            readCount shouldBe 1
            filterCount shouldBe 1
        }
        settlementRepository.count() shouldBe 2

        scenario.settle(date(4)).status shouldBe BatchStatus.COMPLETED
        settlementOf(scene.sellerB, 4).run {
            entryCount shouldBe 1
            payoutAmount shouldBe 54_000
        }
        settlementRepository.count() shouldBe 3 // A는 새 원장이 없어 12/4 정산이 없다
    }

    test("지급 뒤 반품은 지난 정산을 바꾸지 않고 그날 정산에서 상계하며, 모자란 금액은 이월돼 다음 정산에서 한 번만 빠진다") {
        val (order, scene) = paidOn1ConfirmedOn2()
        scenario.settle(date(3))

        clock.set(night(4))
        scenario.payout(date(4))
        settlementRepository.findAll().map { it.status }.toSet() shouldBe setOf(SettlementStatus.CALCULATED) // 입금 예정일 12/7 전
        clock.set(night(7))
        scenario.payout(date(7)).status shouldBe BatchStatus.COMPLETED
        settlementRepository.findAll().all { it.status == SettlementStatus.PAID && it.paidAt == night(7) } shouldBe true
        scenario.payout(date(7)).step("settlementPayoutStep").writeCount shouldBe 0 // 다시 돌려도 대상 없음

        // 12/8 B 2개 반품 → 12/9 정산: −40,000 + 4,000 = −36,000 → 지급 0, 이월 36,000
        clock.set(day(8))
        orderService.refund(order.id!!, order.itemIds()[2], order.userId, 2)
        scenario.relayAll()
        scenario.settle(date(9))
        settlementOf(scene.sellerB, 3).run {
            status shouldBe SettlementStatus.PAID
            payoutAmount shouldBe 54_000
        }
        settlementOf(scene.sellerB, 9).carryOverOut shouldBe 36_000

        // 12/9 B 1개 판매(18,000) → 12/10 확정 → 12/11 정산: 18,000 − 36,000 → 받은 이월 36,000, 넘길 이월 18,000
        clock.set(day(9))
        val small = scenario.placeAndPay(scene, q3 = 1)
        clock.set(day(10))
        orderService.confirm(small.id!!, small.itemIds()[2], small.userId)
        scenario.relayAll()
        scenario.settle(date(11))
        val eleventh = settlementOf(scene.sellerB, 11)
        eleventh.carryOverIn shouldBe 36_000
        eleventh.payoutAmount shouldBe 0
        eleventh.carryOverOut shouldBe 18_000

        // 12/11 B 3개 판매(54,000) → 12/12 확정 → 12/13 정산: 54,000 − 18,000 = 36,000 지급, 이월 전부 소멸
        clock.set(day(11))
        val big = scenario.placeAndPay(scene)
        clock.set(day(12))
        orderService.confirm(big.id!!, big.itemIds()[2], big.userId)
        scenario.relayAll()
        scenario.settle(date(13)).status shouldBe BatchStatus.COMPLETED
        settlementOf(scene.sellerB, 13).run {
            carryOverIn shouldBe 18_000
            payoutAmount shouldBe 36_000
            carryOverOut shouldBe 0
            payoutDate shouldBe date(15) // 일요일 정산 → 월(1) → 화(2)
        }
        carryOverRepository.findAll().sortedBy { it.id }.map { it.amount to it.consumedSettlementId } shouldBe listOf(
            36_000L to eleventh.id,
            18_000L to settlementOf(scene.sellerB, 13).id,
        )
        // B가 받은 돈 합 = B 원장 판매자 몫 합(54,000 − 36,000 + 18,000 + 54,000)
        settlementRepository.findAll().filter { it.sellerId == scene.sellerB }.sumOf { it.payoutAmount } shouldBe 90_000
    }

    test("대사가 어긋나면 Job이 실패하고 어긋난 판매자를 남기며, 고친 뒤 restart하면 대사 Step만 다시 돈다") {
        val (order, scene) = paidOn1ConfirmedOn2()
        scenario.settle(date(3)).status shouldBe BatchStatus.COMPLETED
        val settlementA = settlementOf(scene.sellerA, 3).id!!

        // 누군가 원장 한 줄의 정산 표시를 지웠다
        jdbcTemplate.update("update settlement_ledger_entry set settlement_id = null where order_item_id = ?", order.itemIds()[1])
        val failed = scenario.settle(date(3))
        failed.status shouldBe BatchStatus.FAILED
        failed.step("dailySettlementStep").filterCount shouldBe 1 // A는 이미 정산돼 다시 묶지 않는다
        failed.step("settlementReconciliationStep").run {
            status shouldBe BatchStatus.FAILED
            executionContext.getInt("mismatchCount") shouldBe 1
            executionContext.getString("mismatches") shouldContain "판매자 ${scene.sellerA}: 판매 정산 47000 / 원장 27000"
        }

        jdbcTemplate.update("update settlement_ledger_entry set settlement_id = ? where order_item_id = ?", settlementA, order.itemIds()[1])
        val restarted = scenario.restart(failed)
        restarted.status shouldBe BatchStatus.COMPLETED
        restarted.stepExecutions.map { it.stepName } shouldBe listOf("settlementReconciliationStep")
    }

    test("정산 Step이 중간에 실패해도 restart하면 커밋된 판매자 뒤부터 이어서 읽고, 판매자마다 정산은 하나다") {
        repeat(3) { paidOn1ConfirmedOn2() } // 판매자 6명
        val sellers = jdbcTemplate.queryForList("select distinct seller_id from settlement_ledger_entry order by seller_id", Long::class.java).map { it!! }
        failingService.failOnce.add(sellers[3]) // 두 번째 chunk(판매자 3·4번째)에서 실패

        val failed = scenario.settle(date(3), run = 9_999)
        failed.status shouldBe BatchStatus.FAILED
        settlementRepository.findAll().map { it.sellerId } shouldBe sellers.take(2) // 첫 chunk만 커밋

        val restarted = scenario.restart(failed)
        restarted.status shouldBe BatchStatus.COMPLETED
        restarted.step("dailySettlementStep").readCount shouldBe 4 // 앞 두 명은 다시 읽지 않는다
        settlementRepository.findAll().map { it.sellerId }.sorted() shouldBe sellers
        ledgerEntryRepository.findAll().filter { it.settlementId == null }.shouldBeEmpty()
    }

    /**
     * 시드 7로 한 달(주문·환불·확정·자동확정·릴레이·정산·지급)을 돌리고 돈 항등식을 확인한 뒤, 정산·이월·원장 묶임을 id 없이 돌려준다.
     * 정산 Job만 [settle]로 바꿔 끼워 같은 장면을 방식별로 돌린다(TRUNCATE로 id가 처음부터 다시 매겨져 주문이 똑같이 만들어진다).
     */
    fun randomMonth(settle: (LocalDate) -> JobExecution): List<List<Map<String, Any?>>> {
        val random = Random(7)
        val scenes = List(3) { scenario.scene() }
        data class Item(val orderId: Long, val itemId: Long, val userId: Long, var left: Int)
        fun isConfirmed(itemId: Long): Boolean =
            jdbcTemplate.queryForObject("select confirmed_at is not null from order_item where id = ?", Boolean::class.java, itemId)!!
        val items = mutableListOf<Item>()
        val payDays = List(15) { random.nextInt(1, 4) }
        var carryOverSeen = 0

        for (d in 1..31) {
            clock.set(night(d))
            scenario.autoConfirm(date(d)).status shouldBe BatchStatus.COMPLETED
            scenario.relayAll()
            settle(date(d)).status shouldBe BatchStatus.COMPLETED
            scenario.payout(date(d)).status shouldBe BatchStatus.COMPLETED
            carryOverSeen = maxOf(carryOverSeen, carryOverRepository.findAll().count { it.consumedSettlementId == null })

            clock.set(day(d))
            payDays.withIndex().filter { it.value == d }.forEach {
                val order = scenario.placeAndPay(scenes[it.index % 3], random.nextInt(1, 5), random.nextInt(1, 5), random.nextInt(1, 5))
                order.items.forEach { item -> items += Item(order.id!!, item.id!!, order.userId, item.quantity) }
            }
            if (d > 20) continue // 20일 뒤로는 사용자 행동 없음: 남은 정산·지급이 다 끝나게
            items.filter { it.left > 0 }.forEach { item ->
                when (random.nextInt(20)) { // 하루에 환불 5%, 수동 확정 10%
                    0 -> {
                        val count = random.nextInt(1, item.left + 1)
                        orderService.refund(item.orderId, item.itemId, item.userId, count)
                        item.left -= count
                    }
                    1, 2 -> if (!isConfirmed(item.itemId)) orderService.confirm(item.orderId, item.itemId, item.userId) // 자동확정됐으면 건너뜀
                }
            }
        }

        val settlements = settlementRepository.findAll()
        val carryOvers = carryOverRepository.findAll()
        ledgerEntryRepository.findAll().filter { it.settlementId == null }.shouldBeEmpty()
        settlements.all { it.status == SettlementStatus.PAID } shouldBe true
        settlements.map { it.sellerId to it.settlementDate }.toSet().size shouldBe settlements.size
        carryOverSeen shouldBeGreaterThan 0 // 음수 정산·이월이 실제로 생긴 장면이다

        val (buyerNet, baseNet) = jdbcTemplate.queryForMap(
            """
            select sum(unit_price * quantity - product_discount_amount - cart_discount_amount - refunded_amount) buyer_net,
                   sum(unit_price * quantity - case when product_discount_burden = 'SELLER' then product_discount_amount else 0 end - refunded_base_amount) base_net
            from order_item
            """.trimIndent(),
        ).let { (it["buyer_net"] as Number).toLong() to (it["base_net"] as Number).toLong() }
        val platformDiscountNet = baseNet - buyerNet
        val payout = settlements.sumOf { it.payoutAmount }
        val commission = settlements.sumOf { it.commissionAmount }
        val unrecovered = carryOvers.filter { it.consumedSettlementId == null }.sumOf { it.amount }

        // Σ구매자 순결제 + Σ플랫폼 부담 할인 = Σ판매자 지급 + Σ수수료 − 미회수 이월금
        (buyerNet + platformDiscountNet) shouldBe (payout + commission - unrecovered)
        settlements.sumOf { it.ledgerSellerAmount } shouldBe ledgerEntryRepository.findAll().sumOf { it.sellerAmount }

        return listOf(
            jdbcTemplate.queryForList(
                """
                select seller_id, settlement_date, sale_amount, refund_amount, commission_amount, entry_count,
                       carry_over_in, payout_amount, carry_over_out, payout_date, status
                from settlement order by seller_id, settlement_date
                """.trimIndent(),
            ),
            jdbcTemplate.queryForList(
                """
                select c.seller_id, o.settlement_date origin_date, c.amount, k.settlement_date consumed_date
                from seller_carry_over c join settlement o on o.id = c.origin_settlement_id
                left join settlement k on k.id = c.consumed_settlement_id
                order by c.seller_id, o.settlement_date
                """.trimIndent(),
            ),
            jdbcTemplate.queryForList(
                "select e.id, e.seller_id, s.settlement_date from settlement_ledger_entry e join settlement s on s.id = e.settlement_id order by e.id",
            ),
        )
    }

    test("무작위로 한 달을 돌려도 원장은 전부 한 번씩 정산되고, 돈 항등식이 맞는다") {
        randomMonth { scenario.settle(it) }
    }

    test("같은 한 달을 SQL 집계 Job·파티션 Job으로 돌려도 정산·이월·원장 묶임이 chunk Job과 행 단위로 같다") {
        val chunk = randomMonth { scenario.settle(it) }
        chunk[0].size shouldBeGreaterThan 0
        chunk[1].size shouldBeGreaterThan 0 // 이월이 생기고 소멸하는 장면이다

        scenario.cleanDatabase()
        randomMonth { scenario.settleSql(it) } shouldBe chunk
        for ((gridSize, method) in listOf(2 to SellerPartitionMethod.ID_RANGE, 3 to SellerPartitionMethod.LEDGER_COUNT)) {
            scenario.cleanDatabase()
            randomMonth { scenario.settlePartitioned(it, gridSize, method) } shouldBe chunk
        }
    }

    test("SQL 집계 Job·파티션 Job도 다시 돌리면 정산이 늘지 않고, chunk Job과 섞어 돌려도 판매자마다 정산은 하나다") {
        val (_, scene) = paidOn1ConfirmedOn2()
        // 릴레이가 밀린 주문: B 항목 확정(12/2)이 12/3 정산 뒤에야 원장에 쌓인다
        clock.set(day(1))
        val late = scenario.placeAndPay(scene)
        clock.set(day(2))
        orderService.confirm(late.id!!, late.itemIds()[2], late.userId)

        val first = scenario.settleSql(date(3))
        first.status shouldBe BatchStatus.COMPLETED
        first.step("sqlDailySettlementStep").executionContext.getInt("settlementCount") shouldBe 2
        settlementOf(scene.sellerA, 3).payoutAmount shouldBe 43_110
        settlementOf(scene.sellerB, 3).payoutAmount shouldBe 54_000
        scenario.settleSql(date(3)).step("sqlDailySettlementStep").executionContext.getInt("settlementCount") shouldBe 0

        // 밀린 원장(정산 가능일 12/2)이 쌓여도 12/3 B는 이미 정산돼 어느 방식으로 다시 돌려도 건너뛴다
        scenario.relayAll()
        scenario.settleSql(date(3)).status shouldBe BatchStatus.COMPLETED
        scenario.settlePartitioned(date(3), 2, SellerPartitionMethod.LEDGER_COUNT).status shouldBe BatchStatus.COMPLETED
        scenario.settle(date(3)).step("dailySettlementStep").filterCount shouldBe 1
        settlementRepository.count() shouldBe 2

        // 12/4는 파티션 Job이 잡는다
        scenario.settlePartitioned(date(4), 4, SellerPartitionMethod.ID_RANGE).status shouldBe BatchStatus.COMPLETED
        settlementOf(scene.sellerB, 4).payoutAmount shouldBe 54_000
        scenario.settleSql(date(4)).step("sqlDailySettlementStep").executionContext.getInt("settlementCount") shouldBe 0
        settlementRepository.count() shouldBe 3
        // 밀린 주문의 A 항목 둘은 확정 전이라 아직 정산 대상이 아니다
        ledgerEntryRepository.findAll().filter { it.settlementId == null && it.settleableDate != null }.shouldBeEmpty()
    }
})

/** 원장 표시를 BULK(판매자마다 id IN 한 문장)로 바꿔 같은 장면을 모두 다시 돈다. 기본값 ENTITY와 결과가 같아야 한다 */
@ApplyExtension(SpringExtension::class) // Kotest 확장은 상속되지 않는다
@TestPropertySource(properties = ["commerce.batch.ledger-marking=BULK"])
@Import(MySqlTestcontainersConfig::class, MutableClockConfig::class)
class SettlementBatchBulkMarkingTest(
    @Autowired scenario: BatchScenario,
    @Autowired orderService: OrderService,
    @Autowired settlementRepository: SettlementRepository,
    @Autowired carryOverRepository: SellerCarryOverRepository,
    @Autowired ledgerEntryRepository: LedgerEntryRepository,
    @Autowired failingService: FailOnceDailySettlementService,
    @Autowired clock: MutableClock,
    @Autowired jdbcTemplate: JdbcTemplate,
) : SettlementBatchIntegrationTest(scenario, orderService, settlementRepository, carryOverRepository, ledgerEntryRepository, failingService, clock, jdbcTemplate)
