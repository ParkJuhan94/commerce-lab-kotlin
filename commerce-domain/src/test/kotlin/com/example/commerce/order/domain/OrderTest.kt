package com.example.commerce.order.domain

import com.example.commerce.common.CommerceError
import com.example.commerce.common.CommerceException
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponScope
import com.example.commerce.coupon.domain.DiscountBurden
import com.example.commerce.coupon.domain.DiscountType
import com.example.commerce.product.domain.Product
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.LocalDateTime
import kotlin.random.Random

private val NOW: LocalDateTime = LocalDateTime.of(2026, 12, 10, 12, 0)
private const val SELLER_A = 1L
private const val SELLER_B = 2L

private fun product(id: Long, sellerId: Long, price: Long) = Product(sellerId = sellerId, categoryId = 1, name = "상품$id", price = price).apply { this.id = id }

/** 단위 테스트라 DB가 id를 채우지 않으므로 주문 id와 항목 id를 붙인다 */
private fun Order.withItemIds(): Order = apply {
    id = 100
    items.forEachIndexed { i, item -> item.id = i + 1L }
}

private fun shouldFailWith(error: CommerceError, block: () -> Unit) {
    shouldThrow<CommerceException>(block).error shouldBe error
}

class OrderTest : FunSpec({
    val sellerCoupon = Order.AppliedCoupon(
        issueId = 10,
        coupon = Coupon(name = "A 3천원", totalQuantity = 1, discountValue = 3_000, scope = CouponScope.PRODUCT, burden = DiscountBurden.SELLER, sellerId = SELLER_A),
    )
    val cartCoupon = Order.AppliedCoupon(
        issueId = 20,
        coupon = Coupon(name = "10% 최대 5천원", totalQuantity = 1, discountType = DiscountType.RATE, discountValue = 1_000, maxDiscountAmount = 5_000),
    )

    /** 판매자 A 30,000×1(판매자 쿠폰 3,000) + A 10,000×2 + B 20,000×3, 장바구니 10% 최대 5,000 */
    fun sampleOrder() = Order.place(
        userId = 1,
        lines = listOf(
            Order.Line(product(1, SELLER_A, 30_000), 1, sellerCoupon),
            Order.Line(product(2, SELLER_A, 10_000), 2),
            Order.Line(product(3, SELLER_B, 20_000), 3),
        ),
        cartCoupon = cartCoupon,
        now = NOW,
    ).withItemIds()

    test("상품 쿠폰을 먼저 빼고, 남은 금액에 장바구니 쿠폰을 비례로 나눈다") {
        val order = sampleOrder()

        order.cartDiscountAmount shouldBe 5_000 // 107,000의 10% = 10,700 → 상한 5,000
        order.items.map { it.productDiscountAmount } shouldBe listOf(3_000L, 0L, 0L)
        order.items.map { it.cartDiscountAmount } shouldBe listOf(1_261L, 934L, 2_805L)
        order.items.map { it.paidAmount } shouldBe listOf(25_739L, 19_066L, 57_195L)
        order.paymentAmount shouldBe 102_000 // 110,000 − 3,000 − 5,000
    }

    test("정산 기준금액은 판매자 부담 할인만 빼고, 플랫폼 부담 할인은 플랫폼 비용으로 따로 본다") {
        val order = sampleOrder()

        order.items.map { it.settlementBaseAmount } shouldBe listOf(27_000L, 20_000L, 60_000L)
        order.items.map { it.platformDiscountAmount } shouldBe listOf(1_261L, 934L, 2_805L)
        // 구매자 결제 + 플랫폼 부담 할인 = 정산 기준금액 합
        order.paymentAmount + order.items.sumOf { it.platformDiscountAmount } shouldBe order.items.sumOf { it.settlementBaseAmount }
    }

    test("판매자 부담 쿠폰은 다른 판매자 항목에 쓸 수 없고, 범위가 다른 쿠폰도 쓸 수 없다") {
        shouldFailWith(CommerceError.COUPON_NOT_USABLE) {
            Order.place(1, listOf(Order.Line(product(3, SELLER_B, 20_000), 1, sellerCoupon)), null, NOW)
        }
        shouldFailWith(CommerceError.COUPON_NOT_USABLE) {
            Order.place(1, listOf(Order.Line(product(1, SELLER_A, 30_000), 1, cartCoupon)), null, NOW)
        }
        shouldFailWith(CommerceError.COUPON_NOT_USABLE) {
            Order.place(1, listOf(Order.Line(product(1, SELLER_A, 30_000), 1)), sellerCoupon, NOW)
        }
    }

    test("모의 결제는 주문 금액과 같을 때만 승인하고 한 번만 된다") {
        val order = sampleOrder()

        shouldFailWith(CommerceError.PAYMENT_AMOUNT_MISMATCH) { order.pay(101_999, NOW) }
        order.pay(102_000, NOW)
        order.status shouldBe OrderStatus.PAID
        shouldFailWith(CommerceError.INVALID_ORDER_STATUS) { order.pay(102_000, NOW) }
    }

    test("결제 전에는 환불·구매확정을 할 수 없다") {
        val order = sampleOrder()

        shouldFailWith(CommerceError.INVALID_ORDER_STATUS) { order.refund(1, 1, NOW) }
        shouldFailWith(CommerceError.INVALID_ORDER_STATUS) { order.confirm(1, NOW) }
    }

    test("수량 환불 금액은 누적 비례라 전부 환불하면 결제액이 정확히 돌아온다") {
        // 1,000원 × 3개에 장바구니 1,000원 할인 → 결제액 2,000원은 3으로 나누어떨어지지 않는다
        val order = Order.place(
            userId = 1,
            lines = listOf(Order.Line(product(1, SELLER_A, 1_000), 3)),
            cartCoupon = Order.AppliedCoupon(20, Coupon(name = "1천원", totalQuantity = 1)),
            now = NOW,
        ).withItemIds()
        order.pay(2_000, NOW)

        val refunds = List(3) { order.refund(1, 1, NOW) }

        refunds.map { it.refundAmount } shouldBe listOf(666L, 667L, 667L)
        refunds.map { it.refundedBaseAmount } shouldBe listOf(1_000L, 1_000L, 1_000L)
        // 플랫폼 부담 할인의 환급분(기준금액 환불 − 결제액 환불)도 합하면 원래 할인 1,000원
        refunds.sumOf { it.refundedBaseAmount - it.refundAmount } shouldBe 1_000
        order.status shouldBe OrderStatus.REFUNDED
    }

    test("환불 수량이 남은 수량을 넘으면 거절한다") {
        val order = sampleOrder().apply { pay(102_000, NOW) }

        order.refund(3, 2, NOW)
        shouldFailWith(CommerceError.REFUND_QUANTITY_EXCEEDED) { order.refund(3, 2, NOW) }
        order.items[2].refundedQuantity shouldBe 2
    }

    test("구매확정은 항목마다 한 번이고, 확정한 항목도 환불할 수 있다") {
        val order = sampleOrder().apply { pay(102_000, NOW) }

        order.confirm(1, NOW)
        shouldFailWith(CommerceError.ALREADY_CONFIRMED) { order.confirm(1, NOW) }
        order.refund(1, 1, NOW).refundAmount shouldBe 25_739
    }

    test("전부 환불한 항목은 구매확정할 수 없다") {
        val order = sampleOrder().apply { pay(102_000, NOW) }

        order.refund(2, 2, NOW)
        shouldFailWith(CommerceError.ITEM_FULLY_REFUNDED) { order.confirm(2, NOW) }
        order.status shouldBe OrderStatus.PAID // 다른 항목이 남아 있다
    }

    test("자동확정은 기준 시각 전에 결제한 주문의 미확정·미전부환불 항목만 확정하고, 다시 불러도 그대로다") {
        val order = sampleOrder()
        order.confirmPending(NOW.plusDays(8), NOW.plusDays(8)) shouldBe emptyList() // 결제 전

        order.pay(102_000, NOW)
        order.confirm(1, NOW) // 이미 수동 확정
        order.refund(2, 2, NOW) // 전부 환불
        order.refund(3, 1, NOW) // 일부 환불은 남은 수량이 있어 확정 대상

        order.confirmPending(NOW, NOW.plusDays(7)) shouldBe emptyList() // 기준 시각과 같은 결제는 아직(미만 비교)
        val confirmed = order.confirmPending(NOW.plusSeconds(1), NOW.plusDays(7))
        confirmed.map { it.orderItemId } shouldBe listOf(3L)
        confirmed.single().occurredAt shouldBe NOW.plusDays(7)
        order.confirmPending(NOW.plusSeconds(1), NOW.plusDays(8)) shouldBe emptyList()
    }

    test("무작위로 나눠 환불해도 합은 결제액·정산 기준금액과 정확히 같다") {
        val random = Random(7)
        repeat(2_000) {
            val quantity = random.nextInt(1, 10)
            val order = Order.place(
                userId = 1,
                lines = listOf(Order.Line(product(1, SELLER_A, random.nextLong(1, 100_000)), quantity, sellerCoupon), Order.Line(product(2, SELLER_B, random.nextLong(1, 100_000)), 1)),
                cartCoupon = cartCoupon,
                now = NOW,
            ).withItemIds()
            order.pay(order.paymentAmount, NOW)
            val item = order.items[0]

            var left = quantity
            val refunds = buildList {
                while (left > 0) {
                    val count = random.nextInt(1, left + 1)
                    add(order.refund(1, count, NOW))
                    left -= count
                }
            }

            refunds.all { it.refundAmount >= 0 && it.refundedBaseAmount >= it.refundAmount } shouldBe true
            refunds.sumOf { it.refundAmount } shouldBe item.paidAmount
            refunds.sumOf { it.refundedBaseAmount } shouldBe item.settlementBaseAmount
        }
    }
})
