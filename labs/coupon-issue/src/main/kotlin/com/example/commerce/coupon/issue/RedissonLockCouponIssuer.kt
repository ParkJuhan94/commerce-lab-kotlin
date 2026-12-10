package com.example.commerce.coupon.issue

import com.example.commerce.coupon.domain.CouponIssue
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import org.redisson.api.RLock
import org.redisson.api.RedissonClient
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.TimeUnit

/**
 * B: Redisson 분산락. 쿠폰마다 락 하나를 두고 "락 획득 → 트랜잭션 → 커밋 → 해제" 순서로 처리한다.
 * - 커밋이 끝난 뒤에 락을 푼다. 반대 순서([LockInsideTransactionCouponIssuer], 읽은 값 + 1을 쓴다)는 커밋 전 틈에 다음 요청이
 *   낡은 issued_count를 읽어 정합성이 깨진다
 * - 락을 기다리는 동안에는 트랜잭션도 DB 커넥션도 잡지 않는다. A1은 FOR UPDATE를 기다리는 동안 커넥션을 쥐고 있다
 * - 락 안의 수량 증가는 A2와 같은 조건부 UPDATE다. 예전에는 A0처럼 읽은 값 + 1을 썼는데(락이 한 줄로 세우므로 충분했다),
 *   Redis 다운 때 DB 방식(A2)으로 우회한 요청과 섞이면 서로의 증가분을 덮어써 초과 발급이 난다. 이제 락은 DB에 닿는 요청을
 *   한 줄로 세우는 역할이고, 수량은 DB가 지킨다
 * - Redis가 다운되면 락 획득만 서킷 브레이커로 감싸 빨리 실패시키고 DB 방식으로 발급한다([RedisFallbackGuard]).
 *   락 대기 시간([WAIT_SECONDS])을 넘겨도 실패 대신 DB 방식으로 발급한다
 *
 * leaseTime은 고정값이다(워치독 미사용). 앱이 죽어도 락이 [LEASE_SECONDS] 뒤에 풀리는 대신,
 * 처리가 그보다 길어지면 커밋 전에 락이 만료돼 다른 요청이 들어올 수 있다. 그 경우는 unlock 시점에 감지해 경고 로그로 드러낸다
 * (수량은 조건부 UPDATE가 지키므로 초과 발급으로 이어지지는 않는다).
 * 예외로 던지지 않는 이유: 그 시점에는 트랜잭션이 이미 끝나 결과를 되돌릴 수 없고, 예외를 던지면 발급된 사용자가
 * 실패 응답을 받는다(Redis 장애 실측에서 장애마다 1건씩 나왔다. README "Redis 장애" 참고).
 */
@Service
class RedissonLockCouponIssuer(
    private val redissonClient: RedissonClient,
    private val couponRepository: CouponRepository,
    private val couponIssueRepository: CouponIssueRepository,
    private val transactionTemplate: TransactionTemplate,
    private val redisFallbackGuard: RedisFallbackGuard,
) : CouponIssuer {
    override val strategy = IssueStrategy.B_REDISSON_LOCK

    override fun issue(couponId: Long, userId: Long): IssueResult {
        val lock = redissonClient.getLock(couponLockKey(couponId))
        return redisFallbackGuard.issueOrFallback(
            couponId,
            userId,
            redisCall = { lock.tryLock(WAIT_SECONDS, LEASE_SECONDS, TimeUnit.SECONDS) },
        ) { acquired ->
            if (acquired) {
                issueHoldingLock(lock, couponId, userId)
            } else {
                // 락 대기 시간 초과. Redis 응답 없음 장애에서는 예외 대신 이 값이 온다(락 해제 알림을 기다리다 끝남).
                // 평소 경합으로 기다린 것과 구분할 수 없지만, 락 안의 쓰기도 조건부 UPDATE라 DB 방식으로 발급해도 수량이 어긋나지 않는다
                log.warn("쿠폰 락 대기 시간 {}s 초과, DB 방식으로 발급한다: coupon={}", WAIT_SECONDS, couponId)
                redisFallbackGuard.fallback(couponId, userId)
            }
        }
    }

    private fun issueHoldingLock(lock: RLock, couponId: Long, userId: Long): IssueResult {
        try {
            return try {
                transactionTemplate.execute { issueInTransaction(couponId, userId) }!!
            } catch (e: DataIntegrityViolationException) {
                IssueResult.AlreadyIssued
            }
        } finally {
            release(lock, couponId)
        }
    }

    /**
     * 트랜잭션은 이미 끝났으므로 여기서의 실패는 응답을 바꾸지 않고 로그로만 남긴다.
     * - 락이 이미 없음: leaseTime 만료(두 요청이 겹쳐 들어왔을 수 있다, 수량은 조건부 UPDATE가 지킨다) 또는 Redis 데이터 유실.
     *   unlock하면 IllegalMonitorStateException이라 건너뛴다
     * - Redis 명령 실패(장애): 락은 leaseTime 뒤에 스스로 풀린다
     */
    private fun release(lock: RLock, couponId: Long) {
        runCatching {
            if (lock.isHeldByCurrentThread) {
                lock.unlock()
            } else {
                log.warn("트랜잭션이 끝났을 때 쿠폰 락이 이미 없었다(leaseTime {}s 만료 또는 Redis 데이터 유실): coupon={}", LEASE_SECONDS, couponId)
            }
        }.onFailure { log.warn("쿠폰 락 해제 실패, leaseTime {}s 뒤에 풀린다: coupon={}", LEASE_SECONDS, couponId, it) }
    }

    /** A2와 같은 순서다. 락 밖에서 같은 쿠폰을 쓰는 요청(우회한 A2)이 있어도 수량이 어긋나지 않는다 */
    private fun issueInTransaction(couponId: Long, userId: Long): IssueResult {
        if (couponIssueRepository.existsByCouponIdAndUserId(couponId, userId)) return IssueResult.AlreadyIssued

        if (couponRepository.increaseIssuedCountIfAvailable(couponId) == 0) {
            return if (couponRepository.existsById(couponId)) IssueResult.SoldOut else IssueResult.CouponNotFound
        }

        val issued = couponIssueRepository.saveAndFlush(CouponIssue(coupon = couponRepository.getReferenceById(couponId), userId = userId))
        return IssueResult.Issued(issued.id!!)
    }

    companion object {
        private val log = LoggerFactory.getLogger(RedissonLockCouponIssuer::class.java)

        /** 1,000명이 한 쿠폰에 몰려도 앞 요청들이 끝날 때까지 기다릴 수 있는 시간 */
        const val WAIT_SECONDS = 10L

        /** 요청 하나의 처리(트랜잭션 + 커밋)는 수 ms라 넉넉히 둔다. 이보다 길어지면 락이 먼저 풀린다 */
        const val LEASE_SECONDS = 3L

        fun couponLockKey(couponId: Long) = "coupon:issue-lock:$couponId"
    }
}
