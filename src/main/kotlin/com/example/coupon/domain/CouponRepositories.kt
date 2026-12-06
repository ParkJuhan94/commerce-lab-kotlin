package com.example.coupon.domain

import org.springframework.data.jpa.repository.JpaRepository

interface CouponRepository : JpaRepository<Coupon, Long>

interface CouponIssueRepository : JpaRepository<CouponIssue, Long> {
    fun countByCouponId(couponId: Long): Long

    fun existsByCouponIdAndUserId(couponId: Long, userId: Long): Boolean
}
