package com.example.coupon.issue

import com.example.coupon.domain.CouponIssue
import com.example.coupon.domain.CouponIssueRepository
import com.example.coupon.domain.CouponRepository
import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.ConcurrentHashMap

/**
 * C: Redis 원자 연산. 1인 1매 확인·수량 확인·기록을 Lua 스크립트 하나(`scripts/issue-coupon.lua`)로 Redis에서 끝내고,
 * 통과한 요청만 DB에 쓴다.
 * - 쿠폰마다 발급 사용자 Set 하나를 두고 SCARD를 발급 수로 쓴다. 재고 카운터를 따로 두지 않아 초기화가 필요 없다
 * - 중복 요청과 매진 뒤 요청은 DB에 닿지 않는다(B는 매진 뒤 900건도 락을 거쳐 한 줄로 선다)
 *
 * Redis와 DB는 한 트랜잭션으로 묶이지 않는다. Redis에 기록한 뒤 DB 저장이 실패하면 Set에서 그 사용자를 지워(보상)
 * 자리와 재시도 기회를 돌려준다. 보상까지 실패하거나 그 사이 앱이 죽으면 Redis에만 남은 자리가 생기는데,
 * 이때는 덜 발급되는 쪽으로 어긋난다. 초과 발급 쪽 어긋남은 DB의 조건부 UPDATE가 막는다(README "C 보상" 참고).
 */
@Service
class RedisLuaCouponIssuer(
    private val redisTemplate: StringRedisTemplate,
    private val couponRepository: CouponRepository,
    private val issueWriter: CouponIssueWriter,
) : CouponIssuer {
    override val strategy = IssueStrategy.C_REDIS_LUA

    /** 총수량은 바뀌지 않는 값(val)이라 쿠폰마다 처음 한 번만 DB에서 읽는다. 인스턴스가 여러 개여도 값이 같다 */
    private val totalQuantities = ConcurrentHashMap<Long, Int>()

    override fun issue(couponId: Long, userId: Long): IssueResult {
        // 없는 쿠폰은 Redis에 키를 만들기 전에 돌려보낸다
        val totalQuantity = totalQuantityOf(couponId) ?: return IssueResult.CouponNotFound
        val key = issuedUsersKey(couponId)
        val code = redisTemplate.execute(ISSUE_SCRIPT, listOf(key), userId.toString(), totalQuantity.toString())
        return when (code) {
            ISSUED_CODE -> IssueResult.Issued(writeOrCompensate(key, couponId, userId))
            ALREADY_ISSUED_CODE -> IssueResult.AlreadyIssued
            SOLD_OUT_CODE -> IssueResult.SoldOut
            else -> error("알 수 없는 발급 스크립트 결과: $code")
        }
    }

    /** 없는 쿠폰은 캐시하지 않는다(나중에 만들어질 수 있다) */
    private fun totalQuantityOf(couponId: Long): Int? =
        totalQuantities[couponId]
            ?: couponRepository.findByIdOrNull(couponId)?.totalQuantity?.also { totalQuantities[couponId] = it }

    private fun writeOrCompensate(key: String, couponId: Long, userId: Long): Long {
        try {
            return issueWriter.write(couponId, userId)
        } catch (e: Exception) {
            // DB에 남지 않은 발급을 Redis에서도 지운다. 보상마저 실패하면 Redis에만 자리가 남는다(덜 발급되는 쪽)
            runCatching { redisTemplate.opsForSet().remove(key, userId.toString()) }
                .onFailure { e.addSuppressed(it) }
            throw e
        }
    }

    companion object {
        private val ISSUE_SCRIPT: RedisScript<Long> =
            RedisScript.of(ClassPathResource("scripts/issue-coupon.lua"), Long::class.javaObjectType)

        private const val ISSUED_CODE = 1L
        private const val ALREADY_ISSUED_CODE = 2L
        private const val SOLD_OUT_CODE = 3L

        fun issuedUsersKey(couponId: Long) = "coupon:issued-users:$couponId"
    }
}

/** C의 DB 저장 단계. Redis가 통과시킨 요청만 들어온다. 테스트에서 저장 실패를 주입할 수 있게 인터페이스로 분리했다. */
fun interface CouponIssueWriter {
    /** 저장한 발급 행의 ID를 돌려준다 */
    fun write(couponId: Long, userId: Long): Long
}

/**
 * 발급 행 INSERT와 issued_count 증가를 한 트랜잭션으로 쓴다.
 * - 수량은 Redis가 이미 지켰으므로 DB의 조건부 UPDATE는 Redis와 DB가 어긋났을 때의 마지막 방어선이다
 *   (예: 커밋은 됐는데 응답이 실패로 와서 보상이 Redis 자리를 지운 경우)
 * - UPDATE를 INSERT보다 먼저 실행해 쿠폰 행 X락을 먼저 잡는다(A0의 FK 락 교착 회피, A2와 같은 순서)
 */
@Component
class TransactionalCouponIssueWriter(
    private val couponRepository: CouponRepository,
    private val couponIssueRepository: CouponIssueRepository,
    private val transactionTemplate: TransactionTemplate,
) : CouponIssueWriter {
    override fun write(couponId: Long, userId: Long): Long =
        transactionTemplate.execute {
            check(couponRepository.increaseIssuedCountIfAvailable(couponId) == 1) {
                "Redis는 통과시켰지만 DB 수량이 이미 찼다(Redis와 DB 어긋남): $couponId"
            }
            couponIssueRepository.saveAndFlush(CouponIssue(coupon = couponRepository.getReferenceById(couponId), userId = userId)).id!!
        }
}
