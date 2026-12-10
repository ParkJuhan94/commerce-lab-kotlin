package com.example.commerce.settlement

import com.example.commerce.MutableClock
import com.example.commerce.MutableClockConfig
import com.example.commerce.MySqlTestcontainersConfig
import com.example.commerce.common.CommerceError
import com.example.commerce.common.CommerceException
import com.example.commerce.order.OrderFixtures
import com.example.commerce.order.application.OrderService
import com.example.commerce.order.application.PlaceOrderCommand
import com.example.commerce.order.domain.ItemConfirmed
import com.example.commerce.order.domain.ItemRefund
import com.example.commerce.order.domain.Order
import com.example.commerce.order.domain.OrderEventType
import com.example.commerce.order.domain.OrderRepository
import com.example.commerce.outbox.OrderEventOutbox
import com.example.commerce.outbox.OutboxEvent
import com.example.commerce.outbox.OutboxEventRepository
import com.example.commerce.outbox.OutboxRelay
import com.example.commerce.product.domain.CategoryRepository
import com.example.commerce.product.domain.ProductRepository
import com.example.commerce.settlement.domain.LedgerEntry
import com.example.commerce.settlement.domain.LedgerEntryRepository
import com.example.commerce.settlement.domain.LedgerEntryType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.time.LocalDateTime
import javax.sql.DataSource
import kotlin.random.Random

private fun day(d: Int): LocalDateTime = LocalDateTime.of(2026, 12, d, 10, 0)

/**
 * 주문 서비스 → 아웃박스 → 폴링 릴레이 → 정산 원장을 MySQL 위에서 끝까지 태운다.
 * 스케줄러는 끄고 relayOnce를 직접 불러, 원장이 언제 쌓이는지 테스트가 정한다.
 * 테스트끼리 DB를 같이 쓰므로 단언은 그 테스트가 만든 주문 항목으로 좁히고, 테스트마다 릴레이로 아웃박스를 비우고 끝낸다.
 */
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop", "commerce.outbox.relay.enabled=false"])
@Import(MySqlTestcontainersConfig::class, MutableClockConfig::class)
class SettlementLedgerIntegrationTest(
    @Autowired private val orderService: OrderService,
    @Autowired private val orderRepository: OrderRepository,
    @Autowired private val fixtures: OrderFixtures,
    @Autowired private val relay: OutboxRelay,
    @Autowired private val outbox: OrderEventOutbox,
    @Autowired private val outboxEventRepository: OutboxEventRepository,
    @Autowired private val ledgerEntryRepository: LedgerEntryRepository,
    @Autowired private val categoryRepository: CategoryRepository,
    @Autowired private val productRepository: ProductRepository,
    @Autowired private val clock: MutableClock,
    @Autowired private val jdbcTemplate: JdbcTemplate,
    @Autowired private val transactionTemplate: TransactionTemplate,
    @Autowired private val dataSource: DataSource,
    @Autowired private val jsonMapper: JsonMapper,
) : FunSpec({
    var nextUserId = 1L

    /** 판매자 A 30,000×q1(A 부담 3,000 쿠폰) + A 10,000×q2 + B 20,000×q3, 장바구니 10% 최대 5,000. 결제까지 한다 */
    fun placeAndPay(scene: OrderFixtures.Scene, q1: Int = 1, q2: Int = 2, q3: Int = 3): Order {
        val userId = nextUserId++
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

    fun Order.itemIds(): List<Long> = items.map { it.id!! }

    fun ledger(orderItemId: Long): List<LedgerEntry> = ledgerEntryRepository.findByOrderItemIdOrderByIdAsc(orderItemId)

    fun relayAll() {
        val result = relay.relayOnce()
        result.lockAcquired shouldBe true
        result.failedEventId shouldBe null
    }

    test("결제하면 항목마다 판매 원장이 쌓이고, 요율은 원장에 쓸 때 값으로 복사된다") {
        clock.set(day(1))
        val scene = fixtures.scene()
        val (a1, a2, b) = placeAndPay(scene).itemIds()
        relayAll()

        listOf(a1, a2, b).map { ledger(it).single() }.run {
            map { it.type } shouldBe List(3) { LedgerEntryType.SALE }
            map { it.amount } shouldBe listOf(27_000L, 20_000L, 60_000L) // 판매자 부담 3,000만 빠지고 장바구니 할인(플랫폼)은 안 빠진다
            map { it.commissionRateBp } shouldBe listOf(700, 1_000, 1_000)
            map { it.commissionAmount } shouldBe listOf(1_890L, 2_000L, 6_000L)
            map { it.settleableDate } shouldBe listOf(null, null, null) // 구매확정 전
            map { it.eventId }.toSet().size shouldBe 1 // 결제 이벤트 하나가 세 줄
        }

        // 식품 요율을 13%로 올리면 새 원장만 바뀌고 이미 쌓인 원장은 그대로다
        val food = categoryRepository.findById(productRepository.findById(scene.productA2).get().categoryId).get()
        categoryRepository.save(food.apply { commissionRateBp = 1_300 })
        val (_, a2After, _) = placeAndPay(scene).itemIds()
        relayAll()

        ledger(a2After).single().run {
            commissionRateBp shouldBe 1_300
            commissionAmount shouldBe 2_600
        }
        ledger(a2).single().commissionAmount shouldBe 2_000
    }

    test("확정 전 환불은 구매확정일에 판매와 함께, 확정 뒤 환불은 환불일에 정산 가능해진다") {
        clock.set(day(1))
        val order = placeAndPay(fixtures.scene())
        val b = order.itemIds()[2]
        relayAll()

        orderService.refund(order.id!!, b, order.userId, 1)
        relayAll()
        ledger(b).map { it.settleableDate } shouldBe listOf(null, null)

        clock.set(day(2))
        orderService.confirm(order.id!!, b, order.userId)
        relayAll()
        ledger(b).map { it.settleableDate } shouldBe listOf(LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 2))

        clock.set(day(3))
        orderService.refund(order.id!!, b, order.userId, 1)
        relayAll()
        ledger(b).run {
            map { it.type } shouldBe listOf(LedgerEntryType.SALE, LedgerEntryType.REFUND, LedgerEntryType.REFUND)
            map { it.amount } shouldBe listOf(60_000L, -20_000L, -20_000L)
            map { it.commissionAmount } shouldBe listOf(6_000L, -2_000L, -2_000L)
            map { it.settleableDate } shouldBe listOf(LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 3))
        }
    }

    test("확정 전에 전부 환불한 항목은 마지막 환불일에 판매 + 환불 = 0원으로 정산 가능해진다") {
        clock.set(day(1))
        val order = placeAndPay(fixtures.scene())
        val a2 = order.itemIds()[1]

        clock.set(day(3))
        orderService.refund(order.id!!, a2, order.userId, 1)
        clock.set(day(4))
        orderService.refund(order.id!!, a2, order.userId, 1)
        relayAll() // 결제·환불 두 번을 한 번에: id 순서라 판매가 먼저 쌓인다

        ledger(a2).run {
            map { it.amount } shouldBe listOf(20_000L, -10_000L, -10_000L)
            sumOf { it.amount } shouldBe 0
            sumOf { it.commissionAmount } shouldBe 0
            map { it.settleableDate } shouldBe List(3) { LocalDate.of(2026, 12, 4) }
        }
    }

    test("규칙 위반으로 롤백된 요청은 아웃박스도 남지 않고, 트랜잭션 밖에서는 아웃박스에 쓸 수 없다") {
        val order = placeAndPay(fixtures.scene())
        val before = outboxEventRepository.count()

        shouldThrow<CommerceException> { orderService.refund(order.id!!, order.itemIds()[0], order.userId, 99) }
            .error shouldBe CommerceError.REFUND_QUANTITY_EXCEEDED
        shouldThrow<CommerceException> { orderService.pay(order.id!!, order.userId, order.paymentAmount) }
            .error shouldBe CommerceError.INVALID_ORDER_STATUS
        outboxEventRepository.count() shouldBe before

        shouldThrow<IllegalTransactionStateException> {
            outbox.append(ItemConfirmed(orderId = order.id!!, orderItemId = order.itemIds()[0], sellerId = 1, occurredAt = day(1)))
        }
        relayAll()
    }

    test("무작위로 환불·구매확정을 섞어도 원장 합은 주문과 같고, 돈 항등식과 정산 가능일 규칙이 맞는다") {
        val random = Random(3)
        val scene = fixtures.scene()
        val orders = (1..20).map {
            clock.set(day(1))
            val order = placeAndPay(scene, random.nextInt(1, 5), random.nextInt(1, 5), random.nextInt(1, 5))
            order.items.forEach { item ->
                var left = item.quantity
                var confirmed = false
                repeat(3) {
                    clock.set(day(random.nextInt(2, 10)))
                    when {
                        left > 0 && random.nextBoolean() -> {
                            val count = random.nextInt(1, left + 1)
                            orderService.refund(order.id!!, item.id!!, order.userId, count)
                            left -= count
                        }
                        !confirmed && left > 0 -> {
                            orderService.confirm(order.id!!, item.id!!, order.userId)
                            confirmed = true
                        }
                    }
                    if (random.nextInt(4) == 0) relayAll() // 릴레이가 중간중간 돌아도 결과는 같아야 한다
                }
            }
            order.id!!
        }
        relayAll()

        val items = transactionTemplate.execute { orderRepository.findAllById(orders).flatMap { it.items }.map { it to it.isFullyRefunded } }!!
        var buyerNet = 0L
        var platformDiscountNet = 0L
        var ledgerSeller = 0L
        var ledgerCommission = 0L
        items.forEach { (item, fullyRefunded) ->
            val entries = ledger(item.id!!)
            val sale = entries.first()
            entries.sumOf { it.amount } shouldBe item.settlementBaseAmount - item.refundedBaseAmount
            val commissionNet = entries.sumOf { it.commissionAmount }
            if (fullyRefunded) commissionNet shouldBe 0 else (commissionNet in 0..sale.commissionAmount) shouldBe true

            val settleable = item.isConfirmed || fullyRefunded
            entries.all { (it.settleableDate != null) == settleable } shouldBe true

            buyerNet += item.paidAmount - item.refundedAmount
            platformDiscountNet += (item.settlementBaseAmount - item.refundedBaseAmount) - (item.paidAmount - item.refundedAmount)
            ledgerSeller += entries.sumOf { it.sellerAmount }
            ledgerCommission += commissionNet
        }
        // 구매자 순결제 + 플랫폼 부담 할인 = 판매자 몫 + 수수료 (이월금은 PR3 정산에서 생긴다)
        (buyerNet + platformDiscountNet) shouldBe (ledgerSeller + ledgerCommission)
    }

    test("아웃박스를 처음부터 다시 전달해도 원장은 한 줄도 늘거나 바뀌지 않는다") {
        placeAndPay(fixtures.scene())
        relayAll()
        fun snapshot() = ledgerEntryRepository.findAll().map { listOf(it.id, it.eventId, it.orderItemId, it.amount, it.commissionAmount, it.settleableDate) }
        val before = snapshot()
        val outboxCount = outboxEventRepository.count()

        jdbcTemplate.update("update outbox_event set processed_at = null")
        relay.relayOnce().processed shouldBe outboxCount.toInt()

        snapshot() shouldBe before
    }

    test("다른 곳이 릴레이 이름 락을 쥐고 있으면 이번 주기는 건너뛴다") {
        dataSource.connection.use { other ->
            other.prepareStatement("SELECT GET_LOCK('${OutboxRelay.LOCK_NAME}', 0)").use { it.executeQuery().close() }
            relay.relayOnce().lockAcquired shouldBe false
            other.prepareStatement("SELECT RELEASE_LOCK('${OutboxRelay.LOCK_NAME}')").use { it.executeQuery().close() }
        }
        relay.relayOnce().lockAcquired shouldBe true
    }

    test("처리에 실패한 행에서 멈추고 뒤의 이벤트는 기다리며, 그 행이 풀리면 이어서 처리한다") {
        // 판매 원장이 없는 항목의 환불: 순서가 깨진 이벤트처럼 처리에 실패한다
        val broken = outboxEventRepository.save(
            OutboxEvent(
                aggregateType = OrderEventOutbox.AGGREGATE_TYPE,
                aggregateId = 999_999,
                eventType = OrderEventType.ITEM_REFUNDED.name,
                payload = jsonMapper.writeValueAsString(
                    ItemRefund(999_999, 999_999, 1, 1, 1_000, 1_000, itemConfirmed = false, itemFullyRefunded = false, occurredAt = day(1)),
                ),
                createdAt = day(1),
            ),
        ).id!!
        val (a1, a2, b) = placeAndPay(fixtures.scene()).itemIds()

        repeat(2) {
            relay.relayOnce().run {
                processed shouldBe 0
                failedEventId shouldBe broken
            }
        }
        outboxEventRepository.findById(broken).get().run {
            failCount shouldBe 2
            lastError!! shouldContain "판매 원장이 없는 환불"
        }
        listOf(a1, a2, b).flatMap { ledger(it) }.shouldBeEmpty()

        // 운영자가 원인을 보고 그 행을 처리한 것으로 표시하면 뒤가 이어서 처리된다
        jdbcTemplate.update("update outbox_event set processed_at = now() where id = ?", broken)
        relay.relayOnce().run {
            processed shouldBe 1
            failedEventId shouldBe null
        }
        listOf(a1, a2, b).map { ledger(it).size } shouldBe listOf(1, 1, 1)
    }
})
