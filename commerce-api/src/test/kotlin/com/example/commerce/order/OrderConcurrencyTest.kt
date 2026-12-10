package com.example.commerce.order

import com.example.commerce.MySqlTestcontainersConfig
import com.example.commerce.common.CommerceError
import com.example.commerce.common.CommerceException
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.order.application.OrderService
import com.example.commerce.order.application.PlaceOrderCommand
import com.example.commerce.order.domain.OrderEventType
import com.example.commerce.order.domain.OrderRepository
import com.example.commerce.outbox.OutboxEventRepository
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 요청 [count]개를 한꺼번에 출발시키고, 성공 수와 규칙 위반 코드별 수를 센다(그 밖의 예외는 그대로 실패) */
private fun <T> race(count: Int, action: (Int) -> T): Map<String, Int> {
    val pool = Executors.newFixedThreadPool(count)
    val start = CountDownLatch(1)
    try {
        val futures = (0 until count).map { i ->
            pool.submit<String> {
                start.await()
                try {
                    action(i)
                    "OK"
                } catch (e: CommerceException) {
                    e.error.name
                }
            }
        }
        start.countDown()
        return futures.map { it.get(30, TimeUnit.SECONDS) }.groupingBy { it }.eachCount()
    } finally {
        pool.shutdownNow()
    }
}

/**
 * 같은 주문·같은 쿠폰에 요청이 동시에 몰릴 때 불변식이 지켜지는지 본다.
 * 응답(성공·거절 수)과 저장된 값을 함께 단언한다.
 */
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop", "commerce.outbox.relay.enabled=false"])
@Import(MySqlTestcontainersConfig::class)
class OrderConcurrencyTest(
    @Autowired private val orderService: OrderService,
    @Autowired private val orderRepository: OrderRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
    @Autowired private val fixtures: OrderFixtures,
    @Autowired private val transactionTemplate: TransactionTemplate,
    @Autowired private val outboxEventRepository: OutboxEventRepository,
) : FunSpec({
    /** 이 주문의 아웃박스 행을 종류별로 센다. 성공한 요청 수와 같아야 한다(실패한 요청의 행은 함께 롤백) */
    fun outboxCounts(orderId: Long): Map<String, Int> =
        outboxEventRepository.findAll().filter { it.aggregateId == orderId }.groupingBy { it.eventType }.eachCount()

    fun paidOrder(userId: Long): Pair<Long, List<Long>> {
        val scene = fixtures.scene()
        val order = orderService.place(
            PlaceOrderCommand(
                userId = userId,
                lines = listOf(PlaceOrderCommand.Line(scene.productA1, 1), PlaceOrderCommand.Line(scene.productB, 3)),
                cartCouponIssueId = fixtures.issue(scene.cartCoupon, userId),
            ),
        )
        orderService.pay(order.id!!, userId, order.paymentAmount)
        return order.id!! to order.items.map { it.id!! }
    }

    test("수량 3개 항목에 1개씩 환불 10건이 동시에 오면 3건만 성공하고 환불액 합은 결제액과 같다") {
        val (orderId, itemIds) = paidOrder(userId = 1)

        val results = race(10) { orderService.refund(orderId, itemIds[1], userId = 1, quantity = 1) }

        results shouldBe mapOf("OK" to 3, CommerceError.REFUND_QUANTITY_EXCEEDED.name to 7)
        transactionTemplate.execute {
            val item = orderRepository.findById(orderId).get().items[1]
            item.refundedQuantity shouldBe 3
            item.refundedAmount shouldBe item.paidAmount
        }
        outboxCounts(orderId) shouldBe mapOf(OrderEventType.PAYMENT_COMPLETED.name to 1, OrderEventType.ITEM_REFUNDED.name to 3)
    }

    test("같은 항목 구매확정 10건이 동시에 오면 1건만 성공한다") {
        val (orderId, itemIds) = paidOrder(userId = 2)

        val results = race(10) { orderService.confirm(orderId, itemIds[0], userId = 2) }

        results shouldBe mapOf("OK" to 1, CommerceError.ALREADY_CONFIRMED.name to 9)
        outboxCounts(orderId) shouldBe mapOf(OrderEventType.PAYMENT_COMPLETED.name to 1, OrderEventType.ITEM_CONFIRMED.name to 1)
    }

    test("같은 쿠폰으로 주문 10건이 동시에 오면 1건만 만들어진다") {
        val scene = fixtures.scene()
        val userId = 3L
        val cartIssue = fixtures.issue(scene.cartCoupon, userId)
        val before = orderRepository.count()

        val results = race(10) {
            orderService.place(PlaceOrderCommand(userId, listOf(PlaceOrderCommand.Line(scene.productB, 1)), cartIssue))
        }

        results shouldBe mapOf("OK" to 1, CommerceError.COUPON_NOT_USABLE.name to 9)
        orderRepository.count() - before shouldBe 1
        couponIssueRepository.findById(cartIssue).get().usedOrderId shouldBe orderRepository.findAll().maxOf { it.id!! }
    }
})
