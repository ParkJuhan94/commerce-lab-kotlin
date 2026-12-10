package com.example.commerce.product.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository

/**
 * 카테고리. 판매 수수료율을 갖는다(만분율, 700 = 7%).
 * 요율은 바뀔 수 있어 정산 원장이 기록할 때 복사해 둔다(PR2). 주문 항목은 카테고리 ID만 복사한다.
 */
@Entity
@Table(name = "category")
class Category(
    @Column(nullable = false)
    val name: String,

    @Column(name = "commission_rate_bp", nullable = false)
    var commissionRateBp: Int,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    init {
        require(commissionRateBp in 0..10_000) { "수수료율은 0~10000(만분율)이어야 한다: $commissionRateBp" }
    }
}

/**
 * 상품. 주문 요청은 상품 ID와 수량만 받고 가격은 여기서 읽는다(클라이언트가 보낸 가격을 믿지 않는다).
 * 판매자·카테고리는 다른 애그리거트라 ID로만 가리킨다. 재고는 다루지 않는다.
 */
@Entity
@Table(name = "product")
class Product(
    @Column(name = "seller_id", nullable = false)
    val sellerId: Long,

    @Column(name = "category_id", nullable = false)
    val categoryId: Long,

    @Column(nullable = false)
    val name: String,

    @Column(nullable = false)
    var price: Long,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    init {
        require(price > 0) { "가격은 1원 이상이어야 한다: $price" }
    }
}

interface CategoryRepository : JpaRepository<Category, Long>

interface ProductRepository : JpaRepository<Product, Long>
