package com.example.commerce.coupon.measure

import com.example.commerce.coupon.MySqlTestcontainersConfig
import com.example.commerce.coupon.RedisTestcontainersConfig
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import com.example.commerce.coupon.issue.CouponIssueWriter
import com.example.commerce.coupon.issue.IssueResult
import com.example.commerce.coupon.issue.RedisFallbackGuard
import com.example.commerce.coupon.issue.RedisLuaCouponIssuer
import com.example.commerce.coupon.issue.RequestRunner
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultScriptExecutor
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.data.redis.core.script.ScriptExecutor
import org.springframework.jdbc.core.JdbcTemplate
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/**
 * C가 Redis 유실 뒤 DB에서 Set을 다시 채우는 재구성(README "Redis 장애"의 "고친 뒤")이 몇 번 돌고 얼마나 드는지 잰다.
 * - 재구성은 DB 발급 사용자 전체 읽기 + 그 수만큼 인자를 넘기는 Lua 스크립트다. 둘을 따로 재려고 C 인스턴스를 직접 만들고
 *   발급 행 리포지토리와 Redis 스크립트 실행기만 시간 재는 래퍼로 바꾼다. 재구성 횟수 = DB 읽기 횟수
 * - Lua 스크립트가 도는 동안 Redis는 다른 명령을 처리하지 못한다. 그 시간을 서버 쪽 명령 통계(EVALSHA usec)로 잰다
 * - 유실은 키를 지워서 만든다. 발급 도중 유실은 장애 측정과 같은 FLUSHALL이다
 */
@EnabledIf(MeasureEnabled::class)
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class)
class CResyncMeasurement(
    @Autowired private val redisTemplate: StringRedisTemplate,
    @Autowired private val redisConnectionFactory: RedisConnectionFactory,
    @Autowired private val couponRepository: CouponRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
    @Autowired private val issueWriter: CouponIssueWriter,
    @Autowired private val jdbcTemplate: JdbcTemplate,
    @Autowired private val redisFallbackGuard: RedisFallbackGuard,
) : FunSpec({

    val userIdSeq = AtomicLong(60_000_000)
    val report = StringBuilder()
    val flusher = Executors.newSingleThreadExecutor()
    val resyncSha = RedisScript.of(ClassPathResource("scripts/resync-issued-users.lua"), Long::class.javaObjectType).sha1

    @Suppress("UNCHECKED_CAST")
    fun luaIssuer(timer: SegmentTimer): RedisLuaCouponIssuer {
        val template = StringRedisTemplate(redisConnectionFactory).apply {
            val delegate: ScriptExecutor<*> = DefaultScriptExecutor(this)
            setScriptExecutor(
                proxy(delegate) { method, args, call ->
                    if (method != "execute") return@proxy call()
                    val segment = if ((args[0] as RedisScript<*>).sha1 == resyncSha) "redis:resync" else "redis:issue"
                    timer.time(segment) { call() }
                } as ScriptExecutor<String>,
            )
        }
        val repository = proxy(couponIssueRepository) { method, _, call ->
            when (method) {
                "findUserIdsByCouponId" -> timer.time("db:resync-read") { call() }
                "existsByCouponIdAndUserId" -> timer.time("db:exists") { call() }
                else -> call()
            }
        }
        return RedisLuaCouponIssuer(template, couponRepository, repository, issueWriter.timed(timer), redisFallbackGuard)
    }

    fun resetRedisStats() = redisTemplate.execute { it.serverCommands().resetConfigStats() }

    /** 스크립트(EVALSHA·EVAL) 호출 수와 서버 실행 시간 합(ms). 이 시간 동안 Redis는 다른 명령을 처리하지 못한다 */
    fun scriptServerStats(): Pair<Long, Double> {
        val info = redisTemplate.execute { it.serverCommands().info("commandstats") }!!
        var calls = 0L
        var usec = 0L
        listOf("cmdstat_evalsha", "cmdstat_eval").forEach { key ->
            val fields = info.getProperty(key)?.split(',')?.associate { it.substringBefore('=') to it.substringAfter('=') } ?: return@forEach
            calls += fields.getValue("calls").toLong()
            usec += fields.getValue("usec").toLong()
        }
        return calls to usec / 1_000.0
    }

    /**
     * 수량만큼 이미 다 나간 쿠폰을 만든다. 발급 행은 0~99,999 숫자를 교차 조인으로 만들어 한 문장으로 넣는다.
     * 돌려주는 값: 쿠폰 ID, 발급 사용자 ID 시작값(발급 사용자는 base ~ base+quantity-1, 새 사용자는 base+quantity부터)
     */
    fun soldOutCoupon(quantity: Int): Pair<Long, Long> {
        require(quantity <= 100_000)
        val couponId = couponRepository.save(Coupon(name = "재구성 $quantity", totalQuantity = quantity, issuedCount = quantity)).id!!
        val base = userIdSeq.getAndAdd(quantity + 100_000L)
        val digits = (0..9).joinToString(" UNION ALL ", "(", ")") { "SELECT $it AS n" }
        jdbcTemplate.update(
            """
            INSERT INTO coupon_issue (coupon_id, user_id, issued_at)
            SELECT ?, ? + seq.n, NOW(6) FROM (
                SELECT d1.n + d2.n * 10 + d3.n * 100 + d4.n * 1000 + d5.n * 10000 AS n
                FROM $digits d1 CROSS JOIN $digits d2 CROSS JOIN $digits d3 CROSS JOIN $digits d4 CROSS JOIN $digits d5
            ) seq WHERE seq.n < ?
            """.trimIndent(),
            couponId, base, quantity,
        )
        couponIssueRepository.countByCouponId(couponId) shouldBe quantity.toLong()
        return couponId to base
    }

    /** 이 인스턴스의 총수량 캐시를 채운다. 이미 받은 사용자로 보내 Lua에서 끝나게 한다(Set이 차 있어야 한다) */
    fun prime(issuer: RedisLuaCouponIssuer, couponId: Long, issuedUserId: Long) {
        issuer.issue(couponId, issuedUserId) shouldBe IssueResult.AlreadyIssued
    }

    test("발급 도중 유실(100장, 1,000명): 재구성이 몇 번 도는가") {
        repeat(ROUNDS + 1) { round ->
            val timer = SegmentTimer()
            val issuer = luaIssuer(timer)
            val couponId = couponRepository.save(Coupon(name = "도중 유실 $round", totalQuantity = 100)).id!!
            val base = userIdSeq.getAndAdd(1_000)
            var flush: Future<*>? = null
            resetRedisStats()
            val run = RequestRunner.THREADS.run(1_000) { i ->
                if (i == TRIGGER_INDEX) flush = flusher.submit { redisTemplate.execute { it.serverCommands().flushAll() } }
                timer.time("total") { issuer.issue(couponId, base + i) }
            }
            flush!!.get()
            val (scriptCalls, scriptMs) = scriptServerStats()

            couponIssueRepository.countByCouponId(couponId) shouldBe 100L
            run.count(IssueResult.Issued::class) shouldBe 100
            redisTemplate.opsForSet().size(RedisLuaCouponIssuer.issuedUsersKey(couponId)) shouldBe 100L
            if (round == 0) return@repeat // 워밍업 회차는 버린다

            report.appendLine("[도중 유실 100장] 회차 $round: 1,000명 ${run.elapsedMillis}ms, ${run.outcomes}")
            report.appendLine(timer.report())
            report.appendLine("  Redis 스크립트 ${scriptCalls}회, 서버 실행 합 %.2fms".format(scriptMs))
        }
    }

    test("수량별 재구성 한 번의 비용") {
        QUANTITIES.forEach { quantity ->
            val (couponId, base) = soldOutCoupon(quantity)
            val key = RedisLuaCouponIssuer.issuedUsersKey(couponId)
            // 첫 재구성(스크립트 로딩·JIT)은 버린다. 이 호출로 Set이 차서 prime이 Lua에서 끝난다
            luaIssuer(SegmentTimer()).issue(couponId, base + quantity) shouldBe IssueResult.SoldOut
            val timer = SegmentTimer()
            val issuer = luaIssuer(timer).also { prime(it, couponId, base) }
            val serverMs = mutableListOf<Double>()
            repeat(SINGLE_ROUNDS) { r ->
                redisTemplate.delete(key)
                resetRedisStats()
                timer.time("total") { issuer.issue(couponId, base + quantity + 1 + r) } shouldBe IssueResult.SoldOut
                serverMs += scriptServerStats().second
                redisTemplate.opsForSet().size(key) shouldBe quantity.toLong()
            }
            report.appendLine("[단건 ${"%,d".format(quantity)}장] ${SINGLE_ROUNDS}회, Redis 스크립트 서버 실행(발급+재구성) ${serverMs.joinToString { "%.2f".format(it) }}ms")
            report.appendLine(timer.report())
        }
    }

    test("수량별 유실 직후 1,000명이 몰릴 때") {
        QUANTITIES.forEach { quantity ->
            val (couponId, base) = soldOutCoupon(quantity)
            val key = RedisLuaCouponIssuer.issuedUsersKey(couponId)
            luaIssuer(SegmentTimer()).issue(couponId, base + quantity) shouldBe IssueResult.SoldOut
            repeat(ROUNDS + 1) { round ->
                val timer = SegmentTimer()
                val issuer = luaIssuer(timer).also { prime(it, couponId, base) }
                val newUserBase = base + quantity + 10 + round * 1_000L
                redisTemplate.delete(key)
                resetRedisStats()
                val run = RequestRunner.THREADS.run(1_000) { i -> timer.time("total") { issuer.issue(couponId, newUserBase + i) } }
                val (scriptCalls, scriptMs) = scriptServerStats()

                run.count(IssueResult.SoldOut::class) shouldBe 1_000
                redisTemplate.opsForSet().size(key) shouldBe quantity.toLong()
                couponIssueRepository.countByCouponId(couponId) shouldBe quantity.toLong()
                if (round == 0) return@repeat

                report.appendLine("[몰림 ${"%,d".format(quantity)}장] 회차 $round: 1,000명 ${run.elapsedMillis}ms, ${run.outcomes}")
                report.appendLine(timer.report())
                report.appendLine("  Redis 스크립트 ${scriptCalls}회, 서버 실행 합 %.2fms".format(scriptMs))
            }
        }
    }

    afterSpec {
        flusher.shutdownNow()
        println(report)
        File("build/measure/c-resync.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
    }
}) {
    companion object {
        private const val ROUNDS = 3
        private const val SINGLE_ROUNDS = 5
        private const val TRIGGER_INDEX = 50
        private val QUANTITIES = listOf(100, 1_000, 10_000, 100_000)
    }
}
