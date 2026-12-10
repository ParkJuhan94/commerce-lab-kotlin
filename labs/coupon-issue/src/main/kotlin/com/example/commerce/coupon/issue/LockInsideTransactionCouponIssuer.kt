package com.example.commerce.coupon.issue

import com.example.commerce.coupon.domain.CouponIssue
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import com.example.commerce.coupon.issue.RedissonLockCouponIssuer.Companion.LEASE_SECONDS
import com.example.commerce.coupon.issue.RedissonLockCouponIssuer.Companion.WAIT_SECONDS
import com.example.commerce.coupon.issue.RedissonLockCouponIssuer.Companion.couponLockKey
import org.redisson.api.RedissonClient
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.TimeUnit

/**
 * B의 잘못된 순서: 트랜잭션 "안에서" 락을 잡고, 커밋 "전에" 푼다. @Transactional 메서드 안에서 락을 거는 흔한 실수와 같은 구조다.
 * 락이 풀린 뒤 커밋까지의 틈에 다음 요청이 락을 잡고 아직 커밋되지 않은(=낡은) issued_count를 읽으므로 정합성이 깨진다.
 * 정합성 테스트가 이 순서 버그를 잡는지 확인하려고 A0처럼 일부러 남겨 둔 방식이다.
 */
@Service
class LockInsideTransactionCouponIssuer(
    private val redissonClient: RedissonClient,
    private val couponRepository: CouponRepository,
    private val couponIssueRepository: CouponIssueRepository,
    private val transactionTemplate: TransactionTemplate,
) : CouponIssuer {
    override val strategy = IssueStrategy.B_LOCK_INSIDE_TX

    override fun issue(couponId: Long, userId: Long): IssueResult =
        try {
            transactionTemplate.execute { issueWithLock(couponId, userId) }!!
        } catch (e: DataIntegrityViolationException) {
            IssueResult.AlreadyIssued
        }

    private fun issueWithLock(couponId: Long, userId: Long): IssueResult {
        val lock = redissonClient.getLock(couponLockKey(couponId))
        check(lock.tryLock(WAIT_SECONDS, LEASE_SECONDS, TimeUnit.SECONDS)) { "쿠폰 락 대기 시간 초과: $couponId" }
        try {
            val coupon = couponRepository.findByIdOrNull(couponId)
                ?: return IssueResult.CouponNotFound

            if (couponIssueRepository.existsByCouponIdAndUserId(couponId, userId)) return IssueResult.AlreadyIssued
            if (coupon.isSoldOut()) return IssueResult.SoldOut

            coupon.increaseIssuedCount()
            val issued = couponIssueRepository.saveAndFlush(CouponIssue(coupon = coupon, userId = userId))
            return IssueResult.Issued(issued.id!!)
        } finally {
            lock.unlock() // 여기서 풀리지만 커밋은 execute가 끝난 뒤다
        }
    }
}
