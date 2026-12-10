package com.example.commerce.coupon.issue

import com.example.commerce.coupon.MySqlTestcontainersConfig
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import com.example.commerce.coupon.measure.RedisFault
import com.example.commerce.coupon.measure.ToxiproxyRedisConfig
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.redisson.api.RedissonClient
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.repository.findByIdOrNull
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Redis가 다운되면 B·C가 빨리 실패하고 DB 방식(A2)으로 발급하는지 본다(RedisFallbackGuard).
 * 앱과 Redis 사이의 Toxiproxy로 장애를 넣는다(장애 측정 RedisFailureMeasurement와 같은 구성이라 컨텍스트를 같이 쓴다).
 */
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(MySqlTestcontainersConfig::class, ToxiproxyRedisConfig::class)
class RedisFallbackTest(
    @Autowired private val fault: RedisFault,
    @Autowired private val redisCircuitBreaker: CircuitBreaker,
    @Autowired private val redisTemplate: StringRedisTemplate,
    @Autowired private val couponRepository: CouponRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
    @Autowired private val redissonIssuer: RedissonLockCouponIssuer,
    @Autowired private val luaIssuer: RedisLuaCouponIssuer,
    @Autowired private val conditionalUpdateIssuer: ConditionalUpdateCouponIssuer,
    @Autowired private val redissonClient: RedissonClient,
) : FunSpec({

    val userIdSeq = AtomicLong(3_000_000)

    fun redisUsers(couponId: Long): Set<Long> =
        redisTemplate.opsForSet().members(RedisLuaCouponIssuer.issuedUsersKey(couponId)).orEmpty().map { it.toLong() }.toSet()

    fun dbUsers(couponId: Long): Set<Long> = couponIssueRepository.findUserIdsByCouponId(couponId).toSet()

    /** 장애를 풀고, 앱의 Redis 클라이언트가 다시 명령에 성공할 때까지 기다린다 */
    fun restoreRedis() {
        fault.restore()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (runCatching { redisTemplate.hasKey("recovery-probe") }.isFailure) {
            check(System.nanoTime() < deadline) { "장애를 푼 뒤 30초 안에 Redis 명령이 성공하지 않았다" }
            Thread.sleep(50)
        }
    }

    beforeEach {
        restoreRedis()
        redisCircuitBreaker.reset()
    }

    afterSpec {
        restoreRedis()
        redisCircuitBreaker.reset()
    }

    listOf(
        Triple("B", RedisFault.Mode.CUT, { redissonIssuer }),
        Triple("C", RedisFault.Mode.CUT, { luaIssuer }),
        Triple("C", RedisFault.Mode.BLACKHOLE, { luaIssuer }),
    ).forEach { (name, mode, issuerOf) ->
        test("$name: Redis ${mode.label} 중에는 빨리 실패하고 DB 방식으로 수량·1인 1매를 지킨다") {
            val issuer: CouponIssuer = issuerOf()
            val couponId = couponRepository.save(Coupon(name = "$name 우회 ${mode.label}", totalQuantity = 10)).id!!
            val users = List(30) { userIdSeq.getAndIncrement() }
            fault.inject(mode)

            val slowest = users.maxOf { userId ->
                val start = System.nanoTime()
                issuer.issue(couponId, userId)
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            }

            dbUsers(couponId) shouldBe users.take(10).toSet()
            couponRepository.findByIdOrNull(couponId)!!.issuedCount shouldBe 10
            issuer.issue(couponId, users.first()) shouldBe IssueResult.AlreadyIssued
            redisCircuitBreaker.state shouldBe CircuitBreaker.State.OPEN
            // 기본 설정(응답 타임아웃 3초 + 재시도 4회)에서는 요청 하나가 수 초씩 걸렸다
            slowest shouldBeLessThan 2_000L
        }
    }

    test("B: 락 대기 시간을 넘기면 실패 대신 DB 방식으로 발급한다") {
        // Redis 응답 없음 장애에서는 락 획득이 예외가 아니라 대기 시간 초과(false)로 끝난다. 여기서는 락을 쥐고 놓지 않아 같은 값을 만든다
        val couponId = couponRepository.save(Coupon(name = "B 락 대기 초과", totalQuantity = 1)).id!!
        val heldLock = redissonClient.getLock(RedissonLockCouponIssuer.couponLockKey(couponId))
        // Redisson 락은 스레드 단위 재진입이라, 발급 요청과 다른 스레드가 쥐어야 한다
        val holder = Executors.newSingleThreadExecutor()
        holder.submit { heldLock.lock(RedissonLockCouponIssuer.WAIT_SECONDS * 3, TimeUnit.SECONDS) }.get()
        try {
            val start = System.nanoTime()
            // 락은 다른 스레드가 쥐고 있으므로, Issued는 DB 방식으로 발급됐다는 뜻이다
            redissonIssuer.issue(couponId, userIdSeq.getAndIncrement()).shouldBeInstanceOf<IssueResult.Issued>()
            TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) shouldBeGreaterThanOrEqual RedissonLockCouponIssuer.WAIT_SECONDS - 1
        } finally {
            heldLock.forceUnlock()
            holder.shutdown()
        }
        couponIssueRepository.countByCouponId(couponId) shouldBe 1L
    }

    test("C: 우회 중 발급된 사용자는 복구 뒤에도 AlreadyIssued이고, Redis 발급 기록이 DB를 따라잡는다") {
        val couponId = couponRepository.save(Coupon(name = "C 우회 뒤 복구", totalQuantity = 5)).id!!
        val (u1, u2, u3, u4, u5) = List(5) { userIdSeq.getAndIncrement() }
        listOf(u1, u2).forEach { luaIssuer.issue(couponId, it).shouldBeInstanceOf<IssueResult.Issued>() }

        fault.inject(RedisFault.Mode.CUT)
        listOf(u3, u4).forEach { luaIssuer.issue(couponId, it).shouldBeInstanceOf<IssueResult.Issued>() }
        restoreRedis()
        redisCircuitBreaker.reset()

        // Redis는 u3를 모른다 → 통과시키지만 DB 유니크 제약이 막는다 → DB에서 다시 채운다
        luaIssuer.issue(couponId, u3) shouldBe IssueResult.AlreadyIssued
        redisUsers(couponId) shouldBe setOf(u1, u2, u3, u4)

        luaIssuer.issue(couponId, u5).shouldBeInstanceOf<IssueResult.Issued>()
        luaIssuer.issue(couponId, userIdSeq.getAndIncrement()) shouldBe IssueResult.SoldOut
        redisUsers(couponId) shouldBe dbUsers(couponId)
        dbUsers(couponId) shouldBe setOf(u1, u2, u3, u4, u5)
    }

    test("B와 우회한 A2가 같은 쿠폰에 동시에 써도 수량이 어긋나지 않는다") {
        // 서킷이 열리고 닫히는 경계에서는 락을 쥔 B와 우회한 A2가 함께 쓴다. B가 읽은 값 + 1을 쓰면 A2의 증가분을 덮어쓴다
        val couponId = couponRepository.save(Coupon(name = "B·A2 섞임", totalQuantity = 100)).id!!
        val baseUserId = userIdSeq.getAndAdd(1_000)

        val run = runConcurrently(1_000) { i ->
            val issuer = if (i % 2 == 0) redissonIssuer else conditionalUpdateIssuer
            issuer.issue(couponId, baseUserId + i)
        }

        run.count(IssueResult.Issued::class) shouldBe 100
        couponIssueRepository.countByCouponId(couponId) shouldBe 100L
        couponRepository.findByIdOrNull(couponId)!!.issuedCount shouldBe 100
    }
})
