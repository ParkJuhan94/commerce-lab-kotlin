package com.example.commerce.coupon.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table

/**
 * 선착순 쿠폰. 발급 수량 제어(단계 1)의 대상이라 issuedCount를 var로 둔다.
 * data class가 아닌 일반 class: equals/hashCode/toString이 모든 필드를 쓰면 프록시·지연 로딩과 충돌한다.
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
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    init {
        require(totalQuantity > 0) { "totalQuantity는 1 이상이어야 한다: $totalQuantity" }
    }

    fun isSoldOut(): Boolean = issuedCount >= totalQuantity

    /** 메모리의 값만 바꾼다. 동시성 보장은 호출하는 발급 방식의 책임이다. */
    fun increaseIssuedCount() {
        check(!isSoldOut()) { "매진된 쿠폰의 발급 수를 늘릴 수 없다: id=$id" }
        issuedCount++
    }
}
