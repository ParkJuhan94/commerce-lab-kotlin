package com.example.commerce.coupon.measure

import com.example.commerce.coupon.MySqlTestcontainersConfig
import com.example.commerce.coupon.RedisTestcontainersConfig
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import com.example.commerce.coupon.issue.ConcurrentRunResult
import com.example.commerce.coupon.issue.CouponIssuer
import com.example.commerce.coupon.issue.IssueResult
import com.example.commerce.coupon.issue.IssueStrategy
import com.example.commerce.coupon.issue.RequestRunner
import com.example.commerce.coupon.issue.runWithCoroutines
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 정합성 테스트에서 코루틴 러너가 스레드풀보다 빨랐던 것이 러너 때문인지 가린다. 그때 결과에는 두 변수가 섞여 있었다.
 * - 실행 순서: 스레드풀 테스트가 모두 먼저 돌아 JIT·커넥션 풀 워밍업의 이득을 코루틴이 받았다
 *   → 첫 주기를 버리고, 주기마다 러너 순서를 한 칸씩 돌려 각 러너가 첫째·둘째·셋째 자리에 같은 횟수만큼 서게 한다
 * - 동시 실행 수: 스레드풀은 32, 코루틴(Dispatchers.IO)은 64였다
 *   → 병렬도를 32로 묶은 코루틴(`Dispatchers.IO.limitedParallelism(32)`)을 대조군으로 넣는다
 * 스레드풀 32 vs 코루틴 32의 차이는 러너 자체의 몫이고, 코루틴 32 vs 코루틴 64의 차이는 동시 실행 수의 몫이다.
 */
@EnabledIf(MeasureEnabled::class)
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class)
class RunnerComparisonMeasurement(
    @Autowired private val issuers: List<CouponIssuer>,
    @Autowired private val couponRepository: CouponRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
) : FunSpec({

    val userIdSeq = AtomicLong(50_000_000)
    val report = StringBuilder()

    val arms = listOf(
        RunnerArm("스레드풀 32") { n, task -> RequestRunner.THREADS.run(n, task) },
        RunnerArm("코루틴 32") { n, task -> runWithCoroutines(n, Dispatchers.IO.limitedParallelism(32), task) },
        RunnerArm("코루틴 64") { n, task -> RequestRunner.COROUTINES.run(n, task) },
    )
    val brokenByDesign = setOf(IssueStrategy.A0_NO_SYNC, IssueStrategy.B_LOCK_INSIDE_TX)
    val targets = issuers.filter { it.strategy !in brokenByDesign }.sortedBy { it.strategy }

    test("정합성을 보장하는 방식 × 러너 3종, 주기마다 러너 순서를 돌려 가며") {
        val samples = mutableListOf<RunnerSample>()

        repeat(CYCLES + 1) { cycle ->
            targets.forEach { issuer ->
                val order = arms.indices.map { arms[(it + cycle) % arms.size] }
                order.forEachIndexed { position, arm ->
                    val couponId = couponRepository.save(Coupon(name = "러너 비교 ${issuer.strategy} ${arm.label} $cycle", totalQuantity = 100)).id!!
                    val baseUserId = userIdSeq.getAndAdd(1_000)
                    val run = arm.run(1_000) { i -> issuer.issue(couponId, baseUserId + i) }

                    couponIssueRepository.countByCouponId(couponId) shouldBe 100L
                    run.count(IssueResult.Issued::class) shouldBe 100
                    if (cycle > 0) samples += RunnerSample(issuer.strategy, arm.label, cycle, position, run.elapsedMillis, run.maxInFlight)
                }
            }
        }

        report.appendLine("첫 주기(워밍업)를 버리고 $CYCLES 주기. 각 러너는 주기마다 자리가 한 칸씩 돈다(자리 0 = 그 방식에서 먼저 실행)")
        samples.groupBy { it.strategy }.forEach { (strategy, list) ->
            report.appendLine("[$strategy]")
            arms.forEach { arm ->
                val runs = list.filter { it.arm == arm.label }
                val elapsed = runs.map { it.elapsedMillis }.sorted()
                report.appendLine(
                    "  %-10s 중앙값 %5dms  범위 %5d~%5dms  최대 동시 %s  주기별 %s".format(
                        arm.label, elapsed.median(), elapsed.first(), elapsed.last(),
                        runs.map { it.maxInFlight }.distinct().sorted(), runs.sortedBy { it.cycle }.map { "${it.elapsedMillis}(${it.position})" },
                    ),
                )
            }
            // 같은 주기 안에서 짝지은 비율. 주기마다 부하·GC가 달라도 같은 주기끼리는 조건이 가깝다
            fun ratio(a: String, b: String): String {
                val byCycle = list.groupBy { it.cycle }
                val ratios = byCycle.values.map { c -> c.first { it.arm == a }.elapsedMillis.toDouble() / c.first { it.arm == b }.elapsedMillis }.sorted()
                return "%.2f (%.2f~%.2f)".format((ratios[(ratios.size - 1) / 2] + ratios[ratios.size / 2]) / 2, ratios.first(), ratios.last())
            }
            report.appendLine("  같은 주기 비율 중앙값(범위): 코루틴32/스레드풀32 ${ratio("코루틴 32", "스레드풀 32")}, 코루틴64/코루틴32 ${ratio("코루틴 64", "코루틴 32")}")
            report.appendLine("  자리별 중앙값: " + (0 until arms.size).joinToString { p -> "자리 $p ${list.filter { it.position == p }.map { it.elapsedMillis }.sorted().median()}ms" })
        }
    }

    afterSpec {
        println(report)
        File("build/measure/runner-comparison.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
    }
}) {
    companion object {
        private const val CYCLES = 6
    }
}

class RunnerArm(val label: String, val run: suspend (requests: Int, task: (Int) -> IssueResult) -> ConcurrentRunResult)

data class RunnerSample(val strategy: IssueStrategy, val arm: String, val cycle: Int, val position: Int, val elapsedMillis: Long, val maxInFlight: Int)

/** 정렬된 목록의 중앙값. 짝수 개면 가운데 두 값의 평균 */
private fun List<Long>.median(): Long = (this[(size - 1) / 2] + this[size / 2]) / 2
