package com.example.commerce.coupon.issue

import com.example.commerce.coupon.domain.CouponIssue
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import org.slf4j.LoggerFactory
import org.springframework.core.io.ClassPathResource
import org.springframework.dao.DataIntegrityViolationException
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
 *
 * Redis 데이터가 유실되면(페일오버 등) Set이 비어 이미 발급된 자리와 사용자를 잊는다. DB가 "이미 매진"이나
 * "이미 받은 사용자"라고 답하면 Redis가 DB보다 뒤처졌다는 뜻이므로, 보상 대신 DB의 발급 사용자로 Set을 다시 채우고
 * DB의 답(SoldOut·AlreadyIssued)을 돌려준다. 보상(SREM)만 하면 Set이 100에 다시 닿지 않아 매진 요청이 모두
 * DB까지 내려가 예외로 끝난다(README "Redis 장애" 실측).
 * 응답은 그 사용자 한 명만 DB에서 확인해 정하고, 전체 재구성은 쿠폰마다 이 인스턴스 안에서 한 번에 하나만 돌린다.
 * 요청마다 전체를 다시 채우면 유실 직후 동시 요청 수만큼 겹쳐 10만 장에서 Redis를 1.4초 붙잡았다(README "C 재구성 비용").
 *
 * Redis가 다운되면 발급 스크립트 호출만 서킷 브레이커로 감싸 빨리 실패시키고 DB 방식(A2)으로 발급한다([RedisFallbackGuard]).
 * DB 쓰기가 원래 조건부 UPDATE라 우회한 요청과 섞여도 수량이 어긋나지 않는다.
 */
@Service
class RedisLuaCouponIssuer(
    private val redisTemplate: StringRedisTemplate,
    private val couponRepository: CouponRepository,
    private val couponIssueRepository: CouponIssueRepository,
    private val issueWriter: CouponIssueWriter,
    private val redisFallbackGuard: RedisFallbackGuard,
) : CouponIssuer {
    override val strategy = IssueStrategy.C_REDIS_LUA

    /** 총수량은 바뀌지 않는 값(val)이라 쿠폰마다 처음 한 번만 DB에서 읽는다. 인스턴스가 여러 개여도 값이 같다 */
    private val totalQuantities = ConcurrentHashMap<Long, Int>()

    /** 지금 이 인스턴스에서 Set을 다시 채우는 중인 쿠폰. 앱 인스턴스가 여럿이면 인스턴스 수만큼은 겹칠 수 있다 */
    private val resyncingCoupons = ConcurrentHashMap.newKeySet<Long>()

    override fun issue(couponId: Long, userId: Long): IssueResult {
        // 없는 쿠폰은 Redis에 키를 만들기 전에 돌려보낸다
        val totalQuantity = totalQuantityOf(couponId) ?: return IssueResult.CouponNotFound
        val key = issuedUsersKey(couponId)
        return redisFallbackGuard.issueOrFallback(
            couponId,
            userId,
            redisCall = { redisTemplate.execute(ISSUE_SCRIPT, listOf(key), userId.toString(), totalQuantity.toString()) },
        ) { code ->
            when (code) {
                ISSUED_CODE -> writeOrRecover(key, couponId, userId, totalQuantity)
                ALREADY_ISSUED_CODE -> IssueResult.AlreadyIssued
                SOLD_OUT_CODE -> IssueResult.SoldOut
                else -> error("알 수 없는 발급 스크립트 결과: $code")
            }
        }
    }

    /** 없는 쿠폰은 캐시하지 않는다(나중에 만들어질 수 있다) */
    private fun totalQuantityOf(couponId: Long): Int? =
        totalQuantities[couponId]
            ?: couponRepository.findByIdOrNull(couponId)?.totalQuantity?.also { totalQuantities[couponId] = it }

    private fun writeOrRecover(key: String, couponId: Long, userId: Long, totalQuantity: Int): IssueResult {
        try {
            return IssueResult.Issued(issueWriter.write(couponId, userId))
        } catch (e: SoldOutInDbException) {
            // UPDATE가 INSERT보다 먼저라, 매진 뒤에는 이미 받은 사용자도 유니크 검사까지 가지 않고 여기로 온다.
            // 전체 목록 대신 이 사용자 한 명만 확인한다(유니크 인덱스 한 번)
            val alreadyIssued = couponIssueRepository.existsByCouponIdAndUserId(couponId, userId)
            // 발급 스크립트가 넣은 이 사용자의 자리를 뺀다. 남겨 두면 다시 요청했을 때 받지 않은 쿠폰으로 AlreadyIssued가 된다
            if (!alreadyIssued) redisTemplate.opsForSet().remove(key, userId.toString())
            resyncIfBehind(key, couponId, totalQuantity)
            return if (alreadyIssued) IssueResult.AlreadyIssued else IssueResult.SoldOut
        } catch (e: DataIntegrityViolationException) {
            // (coupon_id, user_id) 유니크 위반: DB에는 이미 받은 사용자인데 Redis가 잊었다
            resyncIfBehind(key, couponId, totalQuantity)
            return IssueResult.AlreadyIssued
        } catch (e: Exception) {
            // DB에 남지 않은 발급을 Redis에서도 지운다. 보상마저 실패하면 Redis에만 자리가 남는다(덜 발급되는 쪽)
            runCatching { redisTemplate.opsForSet().remove(key, userId.toString()) }
                .onFailure { e.addSuppressed(it) }
            throw e
        }
    }

    /**
     * DB의 발급 사용자를 Set에 더한다. 다음 두 경우에는 건너뛴다.
     * - 이 인스턴스에서 같은 쿠폰을 이미 다시 채우는 중이다. 기다리지 않는다: 응답은 이미 DB에서 정했고, 그동안 Redis를
     *   통과한 요청도 각자 DB에서 확인한다
     * - Set이 이미 총수량만큼 찼다. 앞선 재구성이 끝났거나 끝나 가는 중이므로 다시 읽을 필요가 없다
     * Set을 지우고 새로 만들지 않고 더하기만 하는 이유: 지금 Redis를 통과해 DB에 쓰는 중인 요청의 자리를 지우면
     * 그 사이에 다른 요청이 또 통과한다. 그런 요청은 DB에 쓰이면 다음 재구성 때 들어오고, 실패하면 스스로 자리를 뺀다.
     * 쿠폰 수량만큼 사용자 ID를 읽고 스크립트 하나로 넣으므로 10만 장이면 한 번에 Redis를 40ms 남짓 붙잡는다.
     */
    private fun resyncIfBehind(key: String, couponId: Long, totalQuantity: Int) {
        if (!resyncingCoupons.add(couponId)) return
        try {
            if ((redisTemplate.opsForSet().size(key) ?: 0L) >= totalQuantity) return
            val dbUsers = couponIssueRepository.findUserIdsByCouponId(couponId)
            val size = redisTemplate.execute(RESYNC_SCRIPT, listOf(key), *dbUsers.map { it.toString() }.toTypedArray())
            log.warn("Redis 발급 기록이 DB보다 뒤처져 DB에서 다시 채웠다: coupon={}, DB 발급 {}명, Redis Set {}명", couponId, dbUsers.size, size)
        } finally {
            resyncingCoupons.remove(couponId)
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(RedisLuaCouponIssuer::class.java)

        private val RESYNC_SCRIPT: RedisScript<Long> =
            RedisScript.of(ClassPathResource("scripts/resync-issued-users.lua"), Long::class.javaObjectType)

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
            if (couponRepository.increaseIssuedCountIfAvailable(couponId) != 1) throw SoldOutInDbException(couponId)
            couponIssueRepository.saveAndFlush(CouponIssue(coupon = couponRepository.getReferenceById(couponId), userId = userId)).id!!
        }
}

/** Redis는 통과시켰지만 DB 수량이 이미 찼다. Redis가 DB보다 뒤처졌다는 신호다(데이터 유실, 보상이 지운 자리 등) */
class SoldOutInDbException(couponId: Long) : IllegalStateException("Redis는 통과시켰지만 DB 수량이 이미 찼다(Redis와 DB 어긋남): $couponId")
