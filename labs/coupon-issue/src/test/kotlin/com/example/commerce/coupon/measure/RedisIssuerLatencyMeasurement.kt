package com.example.commerce.coupon.measure

import com.example.commerce.coupon.MySqlTestcontainersConfig
import com.example.commerce.coupon.RedisTestcontainersConfig
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import com.example.commerce.coupon.issue.CouponIssueWriter
import com.example.commerce.coupon.issue.CouponIssuer
import com.example.commerce.coupon.issue.RedisFallbackGuard
import com.example.commerce.coupon.issue.RedisLuaCouponIssuer
import com.example.commerce.coupon.issue.RedissonLockCouponIssuer
import com.example.commerce.coupon.issue.RequestRunner
import com.example.commerce.coupon.issue.TransactionalCouponIssueWriter
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import org.redisson.api.RedissonClient
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * B(Redisson)·C(Lua)의 1,000명 처리 시간을 구간별로 나눈다. 비교표 처리 시간과 같은 조건(스레드풀 32, 100장 / 1,000명).
 * - 발급 방식 인스턴스를 빈 대신 여기서 직접 만들고, 협력 객체(트랜잭션·락·Redis 템플릿·Writer)만 시간 재는 래퍼로 바꾼다
 * - 회차마다 Redis 서버의 명령 통계(INFO commandstats)를 초기화했다가 읽어, 요청 하나가 Redis에 몇 번 왕복하는지도 센다
 * - JIT·커넥션 풀 워밍업이 섞이지 않게 방식마다 한 회차를 버리고 [ROUNDS]회를 기록한다
 */
@EnabledIf(MeasureEnabled::class)
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class)
class RedisIssuerLatencyMeasurement(
    @Autowired private val redissonClient: RedissonClient,
    @Autowired private val redisTemplate: StringRedisTemplate,
    @Autowired private val redisConnectionFactory: RedisConnectionFactory,
    @Autowired private val transactionManager: PlatformTransactionManager,
    @Autowired private val couponRepository: CouponRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
    @Autowired private val issueWriter: CouponIssueWriter,
    @Autowired private val redisFallbackGuard: RedisFallbackGuard,
) : FunSpec({

    val userIdSeq = AtomicLong(20_000_000)
    val report = StringBuilder()

    fun redissonIssuer(timer: SegmentTimer): CouponIssuer = RedissonLockCouponIssuer(
        redissonClient.timed(timer), couponRepository, couponIssueRepository, TimedTransactionTemplate(transactionManager, timer), redisFallbackGuard,
    )

    fun luaIssuer(timer: SegmentTimer): CouponIssuer {
        // 운영 빈과 같은 Writer를 쓰되, 트랜잭션 구간도 재려고 TransactionTemplate만 바꾼 인스턴스를 만든다
        check(issueWriter is TransactionalCouponIssueWriter)
        val writer = TransactionalCouponIssueWriter(couponRepository, couponIssueRepository, TimedTransactionTemplate(transactionManager, timer))
        return RedisLuaCouponIssuer(timedStringRedisTemplate(redisConnectionFactory, timer), couponRepository, couponIssueRepository, writer.timed(timer), redisFallbackGuard)
    }

    fun resetRedisStats() = redisTemplate.execute { it.serverCommands().resetConfigStats() }

    /** cmdstat_evalsha:calls=1000,usec=...,usec_per_call=... → "evalsha 1000회(서버 평균 12.3µs)" */
    fun redisStats(): String {
        val info = redisTemplate.execute { it.serverCommands().info("commandstats") }!!
        return info.stringPropertyNames().filter { it.startsWith("cmdstat_") }.sorted()
            .filterNot { it == "cmdstat_config" || it == "cmdstat_info" }
            .joinToString(", ") { key ->
                val fields = info.getProperty(key).split(',').associate { it.substringBefore('=') to it.substringAfter('=') }
                "${key.removePrefix("cmdstat_")} ${fields["calls"]}회(서버 평균 ${fields["usec_per_call"]}µs)"
            }
    }

    /** 락 보유 구간을 시작 순으로 놓고, 앞 요청이 unlock을 마친 시각과 다음 요청이 tryLock을 마친 시각의 차이 */
    fun handoffGaps(holds: Collection<LongRange>): List<Double> =
        holds.sortedBy { it.first }.zipWithNext { prev, next -> (next.first - prev.last) / 1e6 }.sorted()

    suspend fun measure(label: String, issuerOf: (SegmentTimer) -> CouponIssuer) {
        repeat(ROUNDS + 1) { round ->
            val timer = SegmentTimer()
            val issuer = issuerOf(timer)
            val couponId = couponRepository.save(Coupon(name = "$label 구간 측정 $round", totalQuantity = 100)).id!!
            val baseUserId = userIdSeq.getAndAdd(1_000)

            resetRedisStats()
            val run = RequestRunner.THREADS.run(1_000) { i -> timer.time("total") { issuer.issue(couponId, baseUserId + i) } }
            val stats = redisStats()

            couponIssueRepository.countByCouponId(couponId) shouldBe 100L
            if (round == 0) return@repeat // 워밍업 회차는 버린다

            report.appendLine("[$label] 회차 $round: 1,000명 ${run.elapsedMillis}ms, ${run.outcomes}")
            report.appendLine(timer.report())
            if (timer.lockHolds.isNotEmpty()) {
                val holdSum = timer.lockHolds.sumOf { it.last - it.first } / 1e6
                val gaps = handoffGaps(timer.lockHolds)
                report.appendLine(
                    "  락 보유 합 %.1fms (전체의 %.0f%%), 넘겨받는 틈 p50 %.2f p95 %.2f max %.2f ms, 틈 합 %.1fms".format(
                        holdSum, holdSum / run.elapsedMillis * 100, gaps[gaps.size / 2], gaps[(gaps.size * 95) / 100], gaps.last(), gaps.sum(),
                    ),
                )
            }
            report.appendLine("  Redis 명령: $stats")
        }
    }

    test("B Redisson 분산락: 락 대기·트랜잭션·unlock 구간") { measure("B", ::redissonIssuer) }

    test("C Redis Lua: 스크립트·DB 저장 구간") { measure("C", ::luaIssuer) }

    afterSpec {
        println(report)
        File("build/measure/b-c-latency.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
    }
}) {
    companion object {
        private const val ROUNDS = 3
    }
}
