package com.example.commerce.order.application

import com.example.commerce.common.CommerceError
import com.example.commerce.common.CommerceException
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.order.domain.ItemRefund
import com.example.commerce.order.domain.Order
import com.example.commerce.order.domain.OrderRepository
import com.example.commerce.order.domain.OrderStatus
import com.example.commerce.outbox.OrderEventOutbox
import com.example.commerce.product.domain.ProductRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDateTime

/**
 * 주문 유스케이스. 금액·상태 규칙은 Order가 갖고, 여기서는 읽기·쿠폰 사용 표시·락만 맡는다.
 * 인증이 없는 실습이라 userId를 요청으로 받고, 남의 주문은 없는 주문처럼 404로 답한다.
 * 결제·환불·구매확정은 Order가 돌려준 이벤트를 같은 트랜잭션에서 아웃박스에 남긴다(정산 원장은 릴레이가 쌓는다).
 */
@Service
class OrderService(
    private val orderRepository: OrderRepository,
    private val productRepository: ProductRepository,
    private val couponIssueRepository: CouponIssueRepository,
    private val outbox: OrderEventOutbox,
    private val clock: Clock,
) {
    @Transactional
    fun place(command: PlaceOrderCommand): Order {
        val products = productRepository.findAllById(command.lines.map { it.productId }).associateBy { it.id!! }
        val couponIssueIds = listOfNotNull(command.cartCouponIssueId) + command.lines.mapNotNull { it.couponIssueId }
        val issues = couponIssueRepository.findAllWithCouponByIdIn(couponIssueIds).associateBy { it.id!! }

        fun applied(issueId: Long?): Order.AppliedCoupon? {
            if (issueId == null) return null
            val issue = issues[issueId]
            // 남의 쿠폰과 없는 쿠폰을 구분하지 않는다(다른 사용자의 발급 ID를 떠보지 못하게)
            if (issue == null || issue.userId != command.userId) fail(CommerceError.COUPON_NOT_USABLE, "쓸 수 없는 쿠폰이다: $issueId")
            if (issue.usedOrderId != null) fail(CommerceError.COUPON_NOT_USABLE, "이미 쓴 쿠폰이다: $issueId")
            return Order.AppliedCoupon(issueId, issue.coupon)
        }

        val lines = command.lines.map {
            val product = products[it.productId] ?: fail(CommerceError.PRODUCT_NOT_FOUND, "상품이 없다: ${it.productId}")
            Order.Line(product, it.quantity, applied(it.couponIssueId))
        }
        val order = orderRepository.save(Order.place(command.userId, lines, applied(command.cartCouponIssueId), now()))

        // 위의 확인과 여기 사이에 다른 주문이 같은 쿠폰을 쓸 수 있어, 조건부 UPDATE가 마지막으로 막는다(실패하면 주문도 롤백)
        order.usedCouponIssueIds.forEach {
            if (couponIssueRepository.markUsed(it, command.userId, order.id!!) == 0) {
                fail(CommerceError.COUPON_NOT_USABLE, "이미 쓴 쿠폰이다: $it")
            }
        }
        return order
    }

    @Transactional
    fun pay(orderId: Long, userId: Long, amount: Long): Order =
        lockOwnedOrder(orderId, userId).also { outbox.append(it.pay(amount, now())) }

    /** 항목을 수량 단위로 환불한다. 이 환불로 주문 전체가 환불되면 주문에 쓴 쿠폰을 돌려준다 */
    @Transactional
    fun refund(orderId: Long, orderItemId: Long, userId: Long, quantity: Int): ItemRefund {
        val order = lockOwnedOrder(orderId, userId)
        val refund = order.refund(orderItemId, quantity, now())
        outbox.append(refund)
        if (order.status == OrderStatus.REFUNDED) couponIssueRepository.releaseUsedBy(orderId)
        return refund
    }

    @Transactional
    fun confirm(orderId: Long, orderItemId: Long, userId: Long): Order =
        lockOwnedOrder(orderId, userId).also { outbox.append(it.confirm(orderItemId, now())) }

    /**
     * 자동확정(`purchaseAutoConfirmJob`): 주문 행을 잡고 [paidBefore] 전에 결제한 미확정 항목을 모두 확정한다.
     * 사용자 확인 없이 시스템이 부르고, 같은 락을 잡아 수동 확정·환불과 겹쳐도 한 번만 확정된다. 확정한 항목 수를 돌려준다
     */
    @Transactional
    fun autoConfirm(orderId: Long, paidBefore: LocalDateTime): Int {
        val order = orderRepository.findByIdForUpdate(orderId) ?: return 0
        val confirmed = order.confirmPending(paidBefore, now())
        confirmed.forEach(outbox::append)
        return confirmed.size
    }

    private fun lockOwnedOrder(orderId: Long, userId: Long): Order {
        val order = orderRepository.findByIdForUpdate(orderId)
        if (order == null || order.userId != userId) fail(CommerceError.ORDER_NOT_FOUND, "주문이 없다: $orderId")
        return order
    }

    private fun now(): LocalDateTime = LocalDateTime.now(clock)

    private fun fail(error: CommerceError, message: String): Nothing = throw CommerceException(error, message)
}

data class PlaceOrderCommand(
    val userId: Long,
    val lines: List<Line>,
    val cartCouponIssueId: Long? = null,
) {
    data class Line(val productId: Long, val quantity: Int, val couponIssueId: Long? = null)
}
