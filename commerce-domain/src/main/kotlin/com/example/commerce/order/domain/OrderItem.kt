package com.example.commerce.order.domain

import com.example.commerce.common.CommerceError
import com.example.commerce.common.fail
import com.example.commerce.coupon.domain.DiscountBurden
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.LocalDateTime

/**
 * 주문 항목. 판매자·카테고리·가격은 주문 시점 값을 복사해 둔다(상품이 바뀌어도 이 주문의 금액은 그대로).
 * 상태는 Order 루트를 거쳐서만 바꾼다(환불·구매확정).
 *
 * 금액 용어
 * - 판매가(gross) = 단가 × 수량
 * - 결제액(paid) = 판매가 − 상품 쿠폰 할인 − 장바구니 쿠폰 안분액. 구매자가 낸 돈
 * - 정산 기준금액(base) = 판매가 − 판매자 부담 할인. 플랫폼 부담 할인은 빼지 않는다(플랫폼 비용)
 */
@Entity
@Table(name = "order_item")
class OrderItem(
    @Column(name = "product_id", nullable = false)
    val productId: Long,

    @Column(name = "seller_id", nullable = false)
    val sellerId: Long,

    @Column(name = "category_id", nullable = false)
    val categoryId: Long,

    @Column(name = "product_name", nullable = false)
    val productName: String,

    @Column(name = "unit_price", nullable = false)
    val unitPrice: Long,

    @Column(nullable = false)
    val quantity: Int,

    @Column(name = "product_coupon_issue_id")
    val productCouponIssueId: Long?,

    @Column(name = "product_discount_amount", nullable = false)
    val productDiscountAmount: Long,

    /** 상품 쿠폰을 쓰지 않았으면 null */
    @Enumerated(EnumType.STRING)
    @Column(name = "product_discount_burden", length = 10)
    val productDiscountBurden: DiscountBurden?,

    /** 장바구니 쿠폰 안분액. 장바구니 쿠폰은 플랫폼만 부담한다 */
    @Column(name = "cart_discount_amount", nullable = false)
    val cartDiscountAmount: Long,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    @Column(name = "refunded_quantity", nullable = false)
    var refundedQuantity: Int = 0
        protected set

    /** 구매자에게 돌려준 누적 금액 */
    @Column(name = "refunded_amount", nullable = false)
    var refundedAmount: Long = 0
        protected set

    /** 정산 기준금액 중 환불로 빠진 누적 금액(PR2 원장의 REFUND 항목 금액) */
    @Column(name = "refunded_base_amount", nullable = false)
    var refundedBaseAmount: Long = 0
        protected set

    @Column(name = "confirmed_at")
    var confirmedAt: LocalDateTime? = null
        protected set

    init {
        require(quantity > 0) { "수량은 1 이상이어야 한다: $quantity" }
        require(unitPrice > 0) { "단가는 1원 이상이어야 한다: $unitPrice" }
        require(productDiscountAmount >= 0 && cartDiscountAmount >= 0) { "할인액은 0 이상이어야 한다" }
        require((productCouponIssueId == null) == (productDiscountBurden == null)) { "상품 쿠폰을 썼으면 부담 주체가 있어야 한다" }
        require(productCouponIssueId != null || productDiscountAmount == 0L) { "상품 쿠폰 없이 상품 할인이 있다" }
        require(paidAmount >= 0) { "할인이 판매가를 넘는다: 판매가 $grossAmount, 상품 할인 $productDiscountAmount, 장바구니 할인 $cartDiscountAmount" }
    }

    val grossAmount: Long get() = Math.multiplyExact(unitPrice, quantity.toLong())

    val sellerDiscountAmount: Long
        get() = if (productDiscountBurden == DiscountBurden.SELLER) productDiscountAmount else 0

    val platformDiscountAmount: Long
        get() = cartDiscountAmount + if (productDiscountBurden == DiscountBurden.PLATFORM) productDiscountAmount else 0

    val paidAmount: Long get() = grossAmount - productDiscountAmount - cartDiscountAmount

    val settlementBaseAmount: Long get() = grossAmount - sellerDiscountAmount

    val isConfirmed: Boolean get() = confirmedAt != null

    val isFullyRefunded: Boolean get() = refundedQuantity == quantity

    /**
     * [count]개를 환불한다. 금액은 누적 비례로 계산한다: `floor(결제액 × 누적 환불 수량 / 수량) − 이미 환불한 금액`.
     * 회차마다 따로 버리면 원 단위 오차가 쌓이지만, 누적으로 계산하면 전부 환불했을 때 결제액이 정확히 돌아온다.
     * 정산 기준금액도 같은 방식으로 나눈다. 플랫폼 부담 할인의 환급분은 (기준금액 환불 − 결제액 환불)로 정해져
     * 돈 항등식(구매자 결제 + 플랫폼 할인 = 정산 기준금액)이 환불 뒤에도 원 단위로 맞는다.
     * 구매확정한 항목도 환불할 수 있다(반품). 이미 정산됐다면 정산 쪽이 환불한 날의 정산에서 상계한다(PR2~3).
     */
    internal fun refund(count: Int): ItemRefund {
        if (count < 1) fail(CommerceError.INVALID_REQUEST, "환불 수량은 1 이상이어야 한다: $count")
        val cumulative = refundedQuantity + count
        if (cumulative > quantity) {
            fail(CommerceError.REFUND_QUANTITY_EXCEEDED, "환불 가능 수량(${quantity - refundedQuantity})을 넘는다: $count")
        }
        val amount = OrderPricing.proportion(paidAmount, cumulative, quantity) - refundedAmount
        val baseAmount = OrderPricing.proportion(settlementBaseAmount, cumulative, quantity) - refundedBaseAmount
        refundedQuantity = cumulative
        refundedAmount += amount
        refundedBaseAmount += baseAmount
        return ItemRefund(orderItemId = id!!, quantity = count, refundAmount = amount, refundedBaseAmount = baseAmount)
    }

    internal fun confirm(now: LocalDateTime) {
        if (isConfirmed) fail(CommerceError.ALREADY_CONFIRMED, "이미 구매확정한 항목이다: $id")
        if (isFullyRefunded) fail(CommerceError.ITEM_FULLY_REFUNDED, "전부 환불한 항목은 구매확정할 수 없다: $id")
        confirmedAt = now
    }
}

/** 환불 한 번의 결과. PR2에서 ITEM_REFUNDED 이벤트의 내용이 된다 */
data class ItemRefund(
    val orderItemId: Long,
    val quantity: Int,
    val refundAmount: Long,
    val refundedBaseAmount: Long,
)
