package com.example.commerce.coupon.domain

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CouponDiscountTest : FunSpec({
    fun fixed(value: Long) = Coupon(name = "정액", totalQuantity = 1, discountValue = value)
    fun rate(bp: Long, max: Long) = Coupon(name = "정률", totalQuantity = 1, discountType = DiscountType.RATE, discountValue = bp, maxDiscountAmount = max)

    test("정액은 그 금액만큼, 적용 금액을 넘지 않는다") {
        fixed(3_000).discountFor(10_000) shouldBe 3_000
        fixed(3_000).discountFor(2_000) shouldBe 2_000
    }

    test("정률은 원 미만을 버리고 상한을 넘지 않는다") {
        rate(1_000, 5_000).discountFor(12_345) shouldBe 1_234
        rate(1_000, 5_000).discountFor(107_000) shouldBe 5_000
        rate(150, 5_000).discountFor(99) shouldBe 1 // 1.485원 → 1원
    }

    test("정률은 상한이 반드시 있다") {
        shouldThrow<IllegalArgumentException> { Coupon(name = "상한 없음", totalQuantity = 1, discountType = DiscountType.RATE, discountValue = 1_000) }
    }

    test("장바구니 쿠폰은 플랫폼만 부담하고, 판매자 부담 쿠폰은 판매자가 정해져 있다") {
        shouldThrow<IllegalArgumentException> { Coupon(name = "판매자 장바구니", totalQuantity = 1, burden = DiscountBurden.SELLER, sellerId = 1) }
        shouldThrow<IllegalArgumentException> { Coupon(name = "판매자 없음", totalQuantity = 1, scope = CouponScope.PRODUCT, burden = DiscountBurden.SELLER) }
    }

    test("판매자가 정해진 상품 쿠폰은 그 판매자 항목에만 쓴다") {
        val coupon = Coupon(name = "A 판매자", totalQuantity = 1, scope = CouponScope.PRODUCT, burden = DiscountBurden.SELLER, sellerId = 1)
        coupon.isApplicableToSeller(1) shouldBe true
        coupon.isApplicableToSeller(2) shouldBe false
    }
})
