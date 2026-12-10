package com.example.commerce.coupon.issue

import com.example.commerce.coupon.MySqlTestcontainersConfig
import com.example.commerce.coupon.RedisTestcontainersConfig
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.repository.findByIdOrNull
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 테스트가 일부러 일으킨 DB 저장 실패 */
class InjectedFailure : RuntimeException("주입한 DB 저장 실패")

/**
 * 실제 저장을 끝낸 뒤 커밋 직전에 실패시키는 Writer. 바깥 트랜잭션을 열고 그 안에서 실제 Writer를 부르므로
 * 실제 Writer의 트랜잭션은 바깥에 합류하고, 여기서 던진 예외로 INSERT와 UPDATE가 함께 롤백된다.
 */
class FailingCouponIssueWriter(
    private val delegate: CouponIssueWriter,
    private val transactionTemplate: TransactionTemplate,
    private val shouldFail: (callNumber: Int) -> Boolean,
) : CouponIssueWriter {
    private val calls = AtomicInteger()
    val failures = AtomicInteger()

    override fun write(couponId: Long, userId: Long): Long {
        val callNumber = calls.incrementAndGet()
        return transactionTemplate.execute {
            delegate.write(couponId, userId).also {
                if (shouldFail(callNumber)) {
                    failures.incrementAndGet()
                    throw InjectedFailure()
                }
            }
        }
    }
}

/**
 * C의 보상: Redis에 기록한 뒤 DB 저장이 실패하면 Redis에서도 지워, 두 저장소의 발급 수가 늘 같아야 한다.
 * 실패를 주입한 C 인스턴스는 빈이 아니라 여기서 직접 만든다(정합성 테스트의 List<CouponIssuer>에 섞이지 않게).
 */
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class)
class CouponIssueCompensationTest(
    @Autowired private val redisTemplate: StringRedisTemplate,
    @Autowired private val couponRepository: CouponRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
    @Autowired private val issueWriter: CouponIssueWriter,
    @Autowired private val transactionTemplate: TransactionTemplate,
    @Autowired private val redisFallbackGuard: RedisFallbackGuard,
) : FunSpec({

    // 정합성 테스트와 같은 컨텍스트(같은 DB·Redis)를 쓰므로 사용자 ID 대역을 겹치지 않게 둔다
    val userIdSeq = AtomicLong(1_000_000)

    fun issuerFailingWhen(shouldFail: (Int) -> Boolean): Pair<RedisLuaCouponIssuer, FailingCouponIssueWriter> {
        val writer = FailingCouponIssueWriter(issueWriter, transactionTemplate, shouldFail)
        return RedisLuaCouponIssuer(redisTemplate, couponRepository, couponIssueRepository, writer, redisFallbackGuard) to writer
    }

    fun redisIssuedCount(couponId: Long): Long = redisTemplate.opsForSet().size(RedisLuaCouponIssuer.issuedUsersKey(couponId)) ?: 0

    test("DB 저장이 실패하면 Redis의 자리와 사용자 기록을 함께 돌려준다") {
        val couponId = couponRepository.save(Coupon(name = "보상 순차", totalQuantity = 3)).id!!
        val (issuer, _) = issuerFailingWhen { it == 1 }
        val (u1, u2, u3, u4) = List(4) { userIdSeq.getAndIncrement() }

        shouldThrow<InjectedFailure> { issuer.issue(couponId, u1) }
        redisIssuedCount(couponId) shouldBe 0L
        couponIssueRepository.countByCouponId(couponId) shouldBe 0L
        couponRepository.findByIdOrNull(couponId)!!.issuedCount shouldBe 0

        // 사용자 기록이 남았다면 AlreadyIssued, 자리가 남았다면 마지막 사용자가 SoldOut 대신 하나 덜 받는다
        issuer.issue(couponId, u1).shouldBeInstanceOf<IssueResult.Issued>()
        issuer.issue(couponId, u2).shouldBeInstanceOf<IssueResult.Issued>()
        issuer.issue(couponId, u3).shouldBeInstanceOf<IssueResult.Issued>()
        issuer.issue(couponId, u4) shouldBe IssueResult.SoldOut

        redisIssuedCount(couponId) shouldBe 3L
        couponIssueRepository.countByCouponId(couponId) shouldBe 3L
        couponRepository.findByIdOrNull(couponId)!!.issuedCount shouldBe 3
    }

    test("1,000명이 동시에 요청하고 DB 저장이 10번에 1번 실패해도 Redis와 DB의 발급 수가 같다") {
        val couponId = couponRepository.save(Coupon(name = "보상 동시", totalQuantity = 100)).id!!
        val (issuer, writer) = issuerFailingWhen { it % 10 == 0 }
        val baseUserId = userIdSeq.getAndAdd(1_000)

        val run = runConcurrently(requests = 1_000) { i -> issuer.issue(couponId, baseUserId + i) }

        val redisCount = redisIssuedCount(couponId)
        val issuedRows = couponIssueRepository.countByCouponId(couponId)
        val issuedCount = couponRepository.findByIdOrNull(couponId)!!.issuedCount
        println(
            "[C 보상] 1,000명, 실패 ${writer.failures.get()}건: redis=$redisCount, rows=$issuedRows, " +
                "issued_count=$issuedCount, ${run.elapsedMillis}ms, ${run.outcomes} ${run.errorSamples}",
        )

        val issued = run.count(IssueResult.Issued::class)
        val failed = writer.failures.get()
        failed shouldBeGreaterThan 0
        run.outcomes shouldBe mapOf(
            "ERROR:${InjectedFailure::class.simpleName}" to failed,
            outcomeKey(IssueResult.Issued::class) to issued,
            outcomeKey(IssueResult.SoldOut::class) to 1_000 - issued - failed,
        )
        // 실패로 돌려받은 자리를 뒤 요청이 다시 쓸지는 타이밍에 달렸으므로 100장을 다 채우는지는 단언하지 않는다.
        // 지켜야 하는 것은 초과 발급이 없고 세 값(Redis·발급 행·issued_count)과 ISSUED 응답 수가 모두 같다는 것이다
        issued shouldBeLessThanOrEqual 100
        redisCount shouldBe issued.toLong()
        issuedRows shouldBe issued.toLong()
        issuedCount shouldBe issued
    }
})
