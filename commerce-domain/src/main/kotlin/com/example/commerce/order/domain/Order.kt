package com.example.commerce.order.domain

import com.example.commerce.common.CommerceError
import com.example.commerce.common.fail
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponScope
import com.example.commerce.product.domain.Product
import jakarta.persistence.CascadeType
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.OneToMany
import jakarta.persistence.OrderBy
import jakarta.persistence.Table
import java.time.LocalDateTime

/**
 * 주문 애그리거트 루트. 여러 판매자의 상품을 한 주문으로 산다(항목마다 판매자).
 *
 * 루트가 지키는 불변식
 * - 항목의 장바구니 할인 합 = 장바구니 쿠폰 할인액(안분 후)
 * - 항목마다 누적 환불 수량 ≤ 수량, 누적 환불액 ≤ 결제액
 * - 구매확정은 항목마다 한 번
 *
 * 동시에 들어온 환불·구매확정은 서비스가 주문 행을 비관적 락으로 잡고 루트를 거쳐 처리한다.
 */
@Entity
@Table(name = "orders")
class Order private constructor(
    @Column(name = "user_id", nullable = false)
    val userId: Long,

    @Column(name = "cart_coupon_issue_id")
    val cartCouponIssueId: Long?,

    @Column(name = "cart_discount_amount", nullable = false)
    val cartDiscountAmount: Long,

    @Column(name = "created_at", nullable = false)
    val createdAt: LocalDateTime,

    @OneToMany(cascade = [CascadeType.ALL], orphanRemoval = true)
    @JoinColumn(name = "order_id", nullable = false)
    @OrderBy("id")
    private val itemList: MutableList<OrderItem>,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    var status: OrderStatus = OrderStatus.PENDING_PAYMENT
        protected set

    @Column(name = "paid_at")
    var paidAt: LocalDateTime? = null
        protected set

    init {
        check(itemList.sumOf { it.cartDiscountAmount } == cartDiscountAmount) { "항목의 장바구니 할인 합이 쿠폰 할인액과 다르다" }
    }

    val items: List<OrderItem> get() = itemList

    /** 구매자가 낼 금액 = 항목 결제액 합 */
    val paymentAmount: Long get() = itemList.sumOf { it.paidAmount }

    /** 이 주문에 쓴 쿠폰 발급 ID 전부(장바구니 + 상품) */
    val usedCouponIssueIds: List<Long> get() = listOfNotNull(cartCouponIssueId) + itemList.mapNotNull { it.productCouponIssueId }

    /**
     * 모의 결제 승인. PG 대신 금액만 대조한다(결제 요청 금액이 주문 금액과 다르면 승인하지 않는다).
     * 상태를 바꾼 메서드는 바깥에 알릴 사실([OrderEvent])을 돌려주고, 서비스가 같은 트랜잭션에서 아웃박스에 남긴다.
     */
    fun pay(amount: Long, now: LocalDateTime): PaymentCompleted {
        if (status != OrderStatus.PENDING_PAYMENT) fail(CommerceError.INVALID_ORDER_STATUS, "결제 대기 주문이 아니다: $status")
        if (amount != paymentAmount) fail(CommerceError.PAYMENT_AMOUNT_MISMATCH, "결제 금액 $amount ≠ 주문 금액 $paymentAmount")
        status = OrderStatus.PAID
        paidAt = now
        return PaymentCompleted(
            orderId = id!!,
            occurredAt = now,
            items = itemList.map {
                PaymentCompleted.Item(
                    orderItemId = it.id!!,
                    sellerId = it.sellerId,
                    categoryId = it.categoryId,
                    settlementBaseAmount = it.settlementBaseAmount,
                    paidAmount = it.paidAmount,
                )
            },
        )
    }

    /** 항목 [orderItemId]를 [quantity]개 환불한다. 모든 항목이 전부 환불되면 주문이 REFUNDED가 된다 */
    fun refund(orderItemId: Long, quantity: Int, now: LocalDateTime): ItemRefund {
        if (status != OrderStatus.PAID) fail(CommerceError.INVALID_ORDER_STATUS, "결제 완료 주문만 환불할 수 있다: $status")
        val item = item(orderItemId)
        val amounts = item.refund(quantity)
        if (itemList.all { it.isFullyRefunded }) status = OrderStatus.REFUNDED
        return ItemRefund(
            orderId = id!!,
            orderItemId = orderItemId,
            sellerId = item.sellerId,
            quantity = quantity,
            refundAmount = amounts.amount,
            refundedBaseAmount = amounts.baseAmount,
            itemConfirmed = item.isConfirmed,
            itemFullyRefunded = item.isFullyRefunded,
            occurredAt = now,
        )
    }

    /** 항목 [orderItemId]를 구매확정한다(수동). 결제 7일 뒤 자동확정은 PR3의 Job이 같은 메서드를 부른다 */
    fun confirm(orderItemId: Long, now: LocalDateTime): ItemConfirmed {
        if (status != OrderStatus.PAID) fail(CommerceError.INVALID_ORDER_STATUS, "결제 완료 주문만 구매확정할 수 있다: $status")
        val item = item(orderItemId)
        item.confirm(now)
        return ItemConfirmed(orderId = id!!, orderItemId = orderItemId, sellerId = item.sellerId, occurredAt = now)
    }

    /**
     * 자동확정(PR3 `purchaseAutoConfirmJob`): [paidBefore] 전에 결제했으면 아직 확정하지 않았고 전부 환불하지도 않은 항목을 모두 확정한다.
     * 조건이 안 맞으면(결제 대기·전부 환불·아직 기간 전) 빈 목록이라, Job이 같은 주문을 다시 만나도 그대로다.
     * 일부 환불한 항목은 남은 수량이 있어 확정한다(수동 확정과 같은 규칙).
     */
    fun confirmPending(paidBefore: LocalDateTime, now: LocalDateTime): List<ItemConfirmed> {
        val paid = paidAt ?: return emptyList()
        if (status != OrderStatus.PAID || !paid.isBefore(paidBefore)) return emptyList()
        return itemList.filter { !it.isConfirmed && !it.isFullyRefunded }.map { confirm(it.id!!, now) }
    }

    private fun item(orderItemId: Long): OrderItem =
        itemList.find { it.id == orderItemId } ?: fail(CommerceError.ORDER_ITEM_NOT_FOUND, "주문 항목이 없다: $orderItemId")

    /** 주문할 상품 한 줄. [coupon]은 이 항목에 쓸 상품 쿠폰 */
    data class Line(val product: Product, val quantity: Int, val coupon: AppliedCoupon? = null)

    /** 사용자에게 발급된 쿠폰 하나(발급 ID + 쿠폰 조건). 본인 것인지·안 썼는지는 서비스가 확인한다 */
    data class AppliedCoupon(val issueId: Long, val coupon: Coupon)

    companion object {
        /**
         * 주문을 만든다. 할인 계산 순서
         * 1. 상품 쿠폰: 그 항목 판매가에 적용한다. 판매자 부담 쿠폰은 그 판매자 항목에만 쓴다
         * 2. 장바구니 쿠폰: (판매가 − 상품 할인)의 합에 적용하고, 그 금액 비례로 항목에 나눈다
         */
        fun place(userId: Long, lines: List<Line>, cartCoupon: AppliedCoupon?, now: LocalDateTime): Order {
            if (lines.isEmpty()) fail(CommerceError.INVALID_REQUEST, "주문 항목이 없다")
            lines.forEach { if (it.quantity < 1) fail(CommerceError.INVALID_REQUEST, "수량은 1 이상이어야 한다: ${it.quantity}") }

            val couponIssueIds = listOfNotNull(cartCoupon?.issueId) + lines.mapNotNull { it.coupon?.issueId }
            if (couponIssueIds.size != couponIssueIds.toSet().size) fail(CommerceError.COUPON_NOT_USABLE, "같은 쿠폰을 한 주문에 두 번 쓸 수 없다")
            cartCoupon?.let {
                if (it.coupon.scope != CouponScope.CART) fail(CommerceError.COUPON_NOT_USABLE, "장바구니 쿠폰이 아니다: ${it.issueId}")
            }

            val productDiscounts = lines.map { line ->
                val applied = line.coupon ?: return@map 0L
                if (applied.coupon.scope != CouponScope.PRODUCT) fail(CommerceError.COUPON_NOT_USABLE, "상품 쿠폰이 아니다: ${applied.issueId}")
                if (!applied.coupon.isApplicableToSeller(line.product.sellerId)) {
                    fail(CommerceError.COUPON_NOT_USABLE, "다른 판매자의 쿠폰이다: ${applied.issueId}")
                }
                applied.coupon.discountFor(gross(line))
            }
            val remaining = lines.mapIndexed { i, line -> gross(line) - productDiscounts[i] }
            val cartDiscount = cartCoupon?.coupon?.discountFor(remaining.sum()) ?: 0L
            val cartShares = OrderPricing.allocate(cartDiscount, remaining)

            val items = lines.mapIndexed { i, line ->
                OrderItem(
                    productId = line.product.id!!,
                    sellerId = line.product.sellerId,
                    categoryId = line.product.categoryId,
                    productName = line.product.name,
                    unitPrice = line.product.price,
                    quantity = line.quantity,
                    productCouponIssueId = line.coupon?.issueId,
                    productDiscountAmount = productDiscounts[i],
                    productDiscountBurden = line.coupon?.coupon?.burden,
                    cartDiscountAmount = cartShares[i],
                )
            }
            return Order(userId, cartCoupon?.issueId, cartDiscount, now, items.toMutableList())
        }

        private fun gross(line: Line): Long = Math.multiplyExact(line.product.price, line.quantity.toLong())
    }
}

enum class OrderStatus {
    PENDING_PAYMENT,
    PAID,

    /** 모든 항목을 전부 환불했다. 이 주문에 쓴 쿠폰은 다시 쓸 수 있게 돌려준다 */
    REFUNDED,
}
