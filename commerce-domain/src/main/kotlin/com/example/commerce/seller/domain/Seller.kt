package com.example.commerce.seller.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository

/** 오픈마켓 판매자. 정산(PR2~)의 지급 대상이다 */
@Entity
@Table(name = "seller")
class Seller(
    @Column(nullable = false)
    val name: String,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
}

interface SellerRepository : JpaRepository<Seller, Long>
