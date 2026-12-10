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
import io.kotest.matchers.shouldNotBe
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.repository.findByIdOrNull

/**
 * 모든 발급 방식에 같은 시나리오를 돌린다.
 * - 수량 100장에 서로 다른 사용자 1,000명 → 발급 행 정확히 100개, issued_count == 100
 * - 같은 사용자 10번 → 정확히 1장
 * - 없는 쿠폰 → 예외 없이 CouponNotFound
 * 정합성을 보장하는 방식은 최종 상태뿐 아니라 요청별 결과 분포까지 단언한다(예외 0건). 데이터는 맞아도
 * 사용자에게 500을 돌려주는 구현을 걸러내기 위해서다.
 * 동기화 없는 방식(brokenByDesign)은 반대로 "정합성이 깨진다"를 단언한다: 테스트가 버그를 잡는다는 증거.
 * 동시 요청은 스레드풀과 코루틴 두 러너(RequestRunner)로 각각 보낸다. 같은 단언이 동시 실행 수가 달라도 성립하는지 본다.
 */
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class)
class CouponIssueConsistencyTest(
    @Autowired private val issuers: List<CouponIssuer>,
    @Autowired private val couponRepository: CouponRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
) : FunSpec({

    val brokenByDesign = setOf(IssueStrategy.A0_NO_SYNC, IssueStrategy.B_LOCK_INSIDE_TX)
    val userIdSeq = java.util.concurrent.atomic.AtomicLong(1)

    val runs = RequestRunner.entries.flatMap { runner -> issuers.sortedBy { it.strategy }.map { runner to it } }

    runs.forEach { (runner, issuer) ->
        val name = "[$runner] ${issuer.strategy.name}"

        test("$name: 100장에 1,000명이 동시에 요청") {
            val coupon = couponRepository.save(Coupon(name = "$name 선착순", totalQuantity = 100))
            val couponId = coupon.id!!
            val baseUserId = userIdSeq.getAndAdd(1_000)

            val run = runner.run(requests = 1_000) { i -> issuer.issue(couponId, baseUserId + i) }

            val issuedRows = couponIssueRepository.countByCouponId(couponId)
            val issuedCount = couponRepository.findByIdOrNull(couponId)!!.issuedCount
            println("$name 1,000명: rows=$issuedRows, issued_count=$issuedCount, ${run.elapsedMillis}ms, 최대 동시 ${run.maxInFlight}, ${run.outcomes} ${run.errorSamples}")

            if (issuer.strategy in brokenByDesign) {
                (issuedRows to issuedCount) shouldNotBe (100L to 100)
            } else {
                issuedRows shouldBe 100L
                issuedCount shouldBe 100
                run.outcomes shouldBe mapOf(outcomeKey(IssueResult.Issued::class) to 100, outcomeKey(IssueResult.SoldOut::class) to 900)
            }
        }

        test("$name: 같은 사용자가 10번 동시에 요청") {
            val coupon = couponRepository.save(Coupon(name = "$name 1인 1매", totalQuantity = 100))
            val couponId = coupon.id!!
            val userId = userIdSeq.getAndIncrement()

            val run = runner.run(requests = 10) { issuer.issue(couponId, userId) }

            val issuedRows = couponIssueRepository.countByCouponId(couponId)
            println("$name 같은 사용자 10번: rows=$issuedRows, ${run.elapsedMillis}ms, 최대 동시 ${run.maxInFlight}, ${run.outcomes} ${run.errorSamples}")

            // A0도 유니크 제약이 마지막 방어선이라 1인 1매는 지켜져야 한다
            issuedRows shouldBe 1L
            run.count(IssueResult.Issued::class) shouldBe 1
            if (issuer.strategy !in brokenByDesign) {
                run.outcomes shouldBe mapOf(outcomeKey(IssueResult.AlreadyIssued::class) to 9, outcomeKey(IssueResult.Issued::class) to 1)
            }
        }
    }

    // 동시 요청이 없는 시나리오라 러너와 무관하게 방식마다 한 번만 돈다
    issuers.sortedBy { it.strategy }.forEach { issuer ->
        test("${issuer.strategy.name}: 없는 쿠폰에 요청하면 예외가 아니라 CouponNotFound") {
            issuer.issue(couponId = Long.MAX_VALUE, userId = userIdSeq.getAndIncrement()) shouldBe IssueResult.CouponNotFound
        }
    }
})
