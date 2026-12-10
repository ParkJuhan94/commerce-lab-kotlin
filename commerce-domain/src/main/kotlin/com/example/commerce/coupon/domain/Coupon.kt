package com.example.commerce.coupon.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table

/**
 * 선착순 쿠폰. 발급 수량 제어(단계 1)의 대상이라 issuedCount를 var로 둔다.
 * data class가 아닌 일반 class: equals/hashCode/toString이 모든 필드를 쓰면 프록시·지연 로딩과 충돌한다.
 *
 * 커머스(주문)에서 쓰는 할인 조건도 함께 갖는다. 발급 실습(labs)은 수량만 쓰므로, 할인 필드의 기본값은
 * 그때 만들던 쿠폰을 "플랫폼이 부담하는 1,000원 장바구니 쿠폰"으로 본 것이다.
 * - 장바구니 쿠폰은 플랫폼만 부담한다. 판매자 부담 할인은 그 판매자 항목에 쓰는 상품 쿠폰으로만 준다
 * - 정률(RATE)은 만분율(1000 = 10%)이고 원 미만은 버리며 상한이 반드시 있다
 */
@Entity
@Table(name = "coupon")
class Coupon(
    @Column(nullable = false)
    val name: String,

    @Column(name = "total_quantity", nullable = false)
    val totalQuantity: Int,

    @Column(name = "issued_count", nullable = false)
    var issuedCount: Int = 0,

    @Enumerated(EnumType.STRING)
    @Column(name = "discount_type", nullable = false, length = 10)
    val discountType: DiscountType = DiscountType.FIXED,

    /** 정액이면 원, 정률이면 만분율 */
    @Column(name = "discount_value", nullable = false)
    val discountValue: Long = 1_000,

    @Column(name = "max_discount_amount")
    val maxDiscountAmount: Long? = null,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    val scope: CouponScope = CouponScope.CART,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    val burden: DiscountBurden = DiscountBurden.PLATFORM,

    /** 상품 쿠폰을 쓸 수 있는 판매자. null이면 모든 판매자 항목에 쓸 수 있다(플랫폼 부담만) */
    @Column(name = "seller_id")
    val sellerId: Long? = null,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    init {
        require(totalQuantity > 0) { "totalQuantity는 1 이상이어야 한다: $totalQuantity" }
        when (discountType) {
            DiscountType.FIXED -> require(discountValue > 0) { "정액 할인은 1원 이상이어야 한다: $discountValue" }
            DiscountType.RATE -> {
                require(discountValue in 1..10_000) { "정률 할인은 1~10000(만분율)이어야 한다: $discountValue" }
                require(maxDiscountAmount != null) { "정률 할인은 상한이 있어야 한다" }
            }
        }
        maxDiscountAmount?.let { require(it > 0) { "할인 상한은 1원 이상이어야 한다: $it" } }
        if (scope == CouponScope.CART) require(burden == DiscountBurden.PLATFORM) { "장바구니 쿠폰은 플랫폼만 부담한다" }
        if (burden == DiscountBurden.SELLER) require(sellerId != null) { "판매자 부담 쿠폰은 판매자가 정해져 있어야 한다" }
    }

    /**
     * 이 쿠폰을 [amount]원에 적용했을 때의 할인액. 정률은 원 미만을 버리고, 상한과 적용 금액을 넘지 않는다.
     */
    fun discountFor(amount: Long): Long {
        require(amount >= 0) { "적용 금액은 0 이상이어야 한다: $amount" }
        val raw = when (discountType) {
            DiscountType.FIXED -> discountValue
            DiscountType.RATE -> amount * discountValue / 10_000
        }
        return minOf(raw, maxDiscountAmount ?: raw, amount)
    }

    /** 상품 쿠폰을 [itemSellerId] 판매자의 항목에 쓸 수 있는지 */
    fun isApplicableToSeller(itemSellerId: Long): Boolean = sellerId == null || sellerId == itemSellerId

    fun isSoldOut(): Boolean = issuedCount >= totalQuantity

    /** 메모리의 값만 바꾼다. 동시성 보장은 호출하는 발급 방식의 책임이다. */
    fun increaseIssuedCount() {
        check(!isSoldOut()) { "매진된 쿠폰의 발급 수를 늘릴 수 없다: id=$id" }
        issuedCount++
    }
}

enum class DiscountType {
    /** 정액(원) */
    FIXED,

    /** 정률(만분율, 상한 필수) */
    RATE,
}

enum class CouponScope {
    /** 주문 전체에 쓰고 항목 금액 비례로 나눈다 */
    CART,

    /** 항목 하나에 쓴다 */
    PRODUCT,
}

/** 할인을 누가 부담하나. 판매자 부담 할인만 정산 기준금액에서 빠진다 */
enum class DiscountBurden {
    PLATFORM,
    SELLER,
}
