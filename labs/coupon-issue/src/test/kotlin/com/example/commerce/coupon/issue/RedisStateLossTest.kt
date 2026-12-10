package com.example.commerce.coupon.issue

import com.example.commerce.coupon.MySqlTestcontainersConfig
import com.example.commerce.coupon.RedisTestcontainersConfig
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.redisson.api.RedissonClient
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.repository.findByIdOrNull
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.atomic.AtomicLong

/**
 * Redis 상태가 사라졌을 때(페일오버로 데이터 유실 등) 응답이 DB와 맞는지 본다. 장애 실측(README "Redis 장애")에서 나온 두 문제의 회귀 테스트다.
 * - B: 커밋까지 끝낸 뒤 락이 사라져 있으면 예전에는 예외(발급됐는데 실패 응답)였다 → 경고 로그만 남기고 Issued
 * - C: Set이 비면 예전에는 Redis를 다시 통과한 요청이 DB에서 막혀 예외였다 → DB에서 Set을 다시 채우고 SoldOut·AlreadyIssued
 */
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class)
class RedisStateLossTest(
    @Autowired private val redisTemplate: StringRedisTemplate,
    @Autowired private val redissonClient: RedissonClient,
    @Autowired private val transactionManager: PlatformTransactionManager,
    @Autowired private val couponRepository: CouponRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
    @Autowired private val luaIssuer: RedisLuaCouponIssuer,
    @Autowired private val redisFallbackGuard: RedisFallbackGuard,
) : FunSpec({

    // 같은 컨텍스트를 쓰는 다른 테스트와 사용자 ID 대역을 겹치지 않게 둔다
    val userIdSeq = AtomicLong(2_000_000)

    fun redisUsers(couponId: Long): Set<Long> =
        redisTemplate.opsForSet().members(RedisLuaCouponIssuer.issuedUsersKey(couponId)).orEmpty().map { it.toLong() }.toSet()

    test("B: 커밋 뒤 락이 사라져 있어도 발급된 요청은 Issued를 받는다") {
        val couponId = couponRepository.save(Coupon(name = "B 락 유실", totalQuantity = 3)).id!!
        // 트랜잭션이 커밋된 직후 락 키를 지운다(락 안에서 처리하던 중 Redis 데이터가 사라진 상황)
        val losingLockTemplate = object : TransactionTemplate(transactionManager) {
            override fun <T : Any?> execute(action: TransactionCallback<T>): T =
                super.execute(action).also { redisTemplate.delete(RedissonLockCouponIssuer.couponLockKey(couponId)) }
        }
        val issuer = RedissonLockCouponIssuer(redissonClient, couponRepository, couponIssueRepository, losingLockTemplate, redisFallbackGuard)

        issuer.issue(couponId, userIdSeq.getAndIncrement()).shouldBeInstanceOf<IssueResult.Issued>()
        couponIssueRepository.countByCouponId(couponId) shouldBe 1L
    }

    test("C: Redis 발급 기록이 사라지면 DB에서 다시 채우고, 매진·이미 발급을 예외 없이 돌려준다") {
        val couponId = couponRepository.save(Coupon(name = "C Set 유실", totalQuantity = 3)).id!!
        val key = RedisLuaCouponIssuer.issuedUsersKey(couponId)
        val (u1, u2, u3, u4) = List(4) { userIdSeq.getAndIncrement() }
        listOf(u1, u2, u3).forEach { luaIssuer.issue(couponId, it).shouldBeInstanceOf<IssueResult.Issued>() }

        // 이미 받은 사용자: Redis는 통과시키지만 DB 유니크 제약이 막는다 → 다시 채우고 AlreadyIssued
        redisTemplate.delete(key)
        luaIssuer.issue(couponId, u1) shouldBe IssueResult.AlreadyIssued
        redisUsers(couponId) shouldBe setOf(u1, u2, u3)

        // 새 사용자: Redis는 통과시키지만 DB 수량이 찼다 → 다시 채우고 SoldOut. 이 사용자는 Set에 남지 않는다
        redisTemplate.delete(key)
        luaIssuer.issue(couponId, u4) shouldBe IssueResult.SoldOut
        redisUsers(couponId) shouldBe setOf(u1, u2, u3)

        // 다시 채운 뒤로는 Redis에서 바로 걸러진다
        luaIssuer.issue(couponId, u2) shouldBe IssueResult.AlreadyIssued
        luaIssuer.issue(couponId, userIdSeq.getAndIncrement()) shouldBe IssueResult.SoldOut

        couponIssueRepository.countByCouponId(couponId) shouldBe 3L
        couponRepository.findByIdOrNull(couponId)!!.issuedCount shouldBe 3
    }
})
