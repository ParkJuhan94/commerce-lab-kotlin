package com.example.coupon.issue

import com.example.coupon.domain.CouponIssue
import com.example.coupon.domain.CouponIssueRepository
import com.example.coupon.domain.CouponRepository
import org.redisson.api.RedissonClient
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.TimeUnit

/**
 * B: Redisson 분산락. 쿠폰마다 락 하나를 두고 "락 획득 → 트랜잭션 → 커밋 → 해제" 순서로 처리한다.
 * - 커밋이 끝난 뒤에 락을 풀어야 다음 요청이 최신 issued_count를 읽는다(반대 순서는 [LockInsideTransactionCouponIssuer])
 * - 락을 기다리는 동안에는 트랜잭션도 DB 커넥션도 잡지 않는다. A1은 FOR UPDATE를 기다리는 동안 커넥션을 쥐고 있다
 * - 락 안의 DB 처리는 A0과 같다(락이 한 줄로 세우므로 DB 수준의 동기화가 따로 필요 없다)
 *
 * leaseTime은 고정값이다(워치독 미사용). 앱이 죽어도 락이 [LEASE_SECONDS] 뒤에 풀리는 대신,
 * 처리가 그보다 길어지면 커밋 전에 락이 만료돼 다른 요청이 들어올 수 있다. 그 경우는 unlock 시점에 감지해 예외로 드러낸다.
 */
@Service
class RedissonLockCouponIssuer(
    private val redissonClient: RedissonClient,
    private val couponRepository: CouponRepository,
    private val couponIssueRepository: CouponIssueRepository,
    private val transactionTemplate: TransactionTemplate,
) : CouponIssuer {
    override val strategy = IssueStrategy.B_REDISSON_LOCK

    override fun issue(couponId: Long, userId: Long): IssueResult {
        val lock = redissonClient.getLock(couponLockKey(couponId))
        check(lock.tryLock(WAIT_SECONDS, LEASE_SECONDS, TimeUnit.SECONDS)) { "쿠폰 락 대기 시간 초과: $couponId" }
        try {
            return try {
                transactionTemplate.execute { issueInTransaction(couponId, userId) }!!
            } catch (e: DataIntegrityViolationException) {
                IssueResult.AlreadyIssued
            }
        } finally {
            // 만료로 이미 풀린 락을 unlock하면 IllegalMonitorStateException이 난다. 만료 자체가 정합성 위험이라 숨기지 않는다
            check(lock.isHeldByCurrentThread) { "커밋 전에 락이 만료됐다(leaseTime ${LEASE_SECONDS}s 초과): $couponId" }
            lock.unlock()
        }
    }

    private fun issueInTransaction(couponId: Long, userId: Long): IssueResult {
        val coupon = couponRepository.findByIdOrNull(couponId)
            ?: return IssueResult.CouponNotFound

        if (couponIssueRepository.existsByCouponIdAndUserId(couponId, userId)) return IssueResult.AlreadyIssued
        if (coupon.isSoldOut()) return IssueResult.SoldOut

        coupon.increaseIssuedCount() // 락이 한 줄로 세우고 앞 요청은 커밋까지 끝났으므로 <읽은 값 + 1>이 최신 값이다
        val issued = couponIssueRepository.saveAndFlush(CouponIssue(coupon = coupon, userId = userId))
        return IssueResult.Issued(issued.id!!)
    }

    companion object {
        /** 1,000명이 한 쿠폰에 몰려도 앞 요청들이 끝날 때까지 기다릴 수 있는 시간 */
        const val WAIT_SECONDS = 10L

        /** 요청 하나의 처리(트랜잭션 + 커밋)는 수 ms라 넉넉히 둔다. 이보다 길어지면 락이 먼저 풀린다 */
        const val LEASE_SECONDS = 3L

        fun couponLockKey(couponId: Long) = "coupon:issue-lock:$couponId"
    }
}
