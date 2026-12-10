package com.example.commerce.coupon.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.LocalDateTime

/**
 * 쿠폰 발급 행. (coupon_id, user_id) 유니크 제약이 "1인 1매"의 마지막 방어선이다.
 */
@Entity
@Table(
    name = "coupon_issue",
    uniqueConstraints = [
        UniqueConstraint(name = "uk_coupon_issue_coupon_user", columnNames = ["coupon_id", "user_id"]),
    ],
)
class CouponIssue(
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "coupon_id", nullable = false)
    val coupon: Coupon,

    @Column(name = "user_id", nullable = false)
    val userId: Long,

    @Column(name = "issued_at", nullable = false)
    val issuedAt: LocalDateTime = LocalDateTime.now(),
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
}
