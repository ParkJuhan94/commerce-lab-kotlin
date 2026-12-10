package com.example.commerce.coupon.domain

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface CouponRepository : JpaRepository<Coupon, Long> {
    /** A1: SELECT ... FOR UPDATE. 같은 쿠폰의 발급 트랜잭션을 이 행의 X락 순서대로 줄 세운다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Coupon c where c.id = :id")
    fun findByIdForUpdate(id: Long): Coupon?

    /**
     * A2: 수량 검사와 증가를 한 문장으로 한다. 반환값(영향받은 행 수)이 0이면 매진이거나 쿠폰이 없다.
     * 영속성 컨텍스트를 거치지 않는 벌크 연산이라, 같은 트랜잭션에서 이미 읽은 Coupon 엔티티가 있다면 값이 낡는다.
     */
    @Modifying
    @Query(
        "update Coupon c set c.issuedCount = c.issuedCount + 1 " +
            "where c.id = :id and c.issuedCount < c.totalQuantity",
    )
    fun increaseIssuedCountIfAvailable(id: Long): Int
}

interface CouponIssueRepository : JpaRepository<CouponIssue, Long> {
    fun countByCouponId(couponId: Long): Long

    fun existsByCouponIdAndUserId(couponId: Long, userId: Long): Boolean

    /** C: Redis 발급 기록이 유실됐을 때 DB에서 다시 채우는 데 쓴다 */
    @Query("select ci.userId from CouponIssue ci where ci.coupon.id = :couponId")
    fun findUserIdsByCouponId(couponId: Long): List<Long>

    /** 주문: 쿠폰 조건을 함께 보려고 쿠폰까지 한 번에 읽는다 */
    @Query("select ci from CouponIssue ci join fetch ci.coupon where ci.id in :ids")
    fun findAllWithCouponByIdIn(ids: Collection<Long>): List<CouponIssue>

    /**
     * 주문: 아직 안 쓴 본인 쿠폰일 때만 이 주문에 쓴 것으로 표시한다. 0이면 이미 쓰였거나 본인 것이 아니다.
     * 읽고 검사한 뒤 쓰는 사이에 다른 주문이 같은 쿠폰을 쓰는 경우를 이 조건이 막는다.
     */
    @Modifying
    @Query(
        "update CouponIssue ci set ci.usedOrderId = :orderId " +
            "where ci.id = :id and ci.userId = :userId and ci.usedOrderId is null",
    )
    fun markUsed(id: Long, userId: Long, orderId: Long): Int

    /** 주문이 전부 환불되면 그 주문에 쓴 쿠폰을 다시 쓸 수 있게 한다 */
    @Modifying
    @Query("update CouponIssue ci set ci.usedOrderId = null where ci.usedOrderId = :orderId")
    fun releaseUsedBy(orderId: Long): Int
}
