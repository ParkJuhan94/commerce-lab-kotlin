package com.example.commerce.coupon.measure

import com.example.commerce.coupon.MySqlTestcontainersConfig
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import com.example.commerce.coupon.issue.CouponIssuer
import com.example.commerce.coupon.issue.IssueResult
import com.example.commerce.coupon.issue.RedisLuaCouponIssuer
import com.example.commerce.coupon.issue.RedissonLockCouponIssuer
import com.example.commerce.coupon.issue.RequestRunner
import eu.rekawek.toxiproxy.Proxy
import eu.rekawek.toxiproxy.ToxiproxyClient
import eu.rekawek.toxiproxy.model.ToxicDirection
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import org.redisson.Redisson
import org.redisson.api.RedissonClient
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.redis.autoconfigure.DataRedisConnectionDetails
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.repository.findByIdOrNull
import org.springframework.jdbc.core.JdbcTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.toxiproxy.ToxiproxyContainer
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Redis 장애가 B(Redisson 분산락)·C(Lua)에 어떻게 드러나는지 잰다. 비교표 "Redis 장애 시" 칸의 설계상 분석을 실측으로 바꾸려는 것이다.
 * - 앱과 Redis 사이에 Toxiproxy를 두고 장애를 넣는다. Redisson 클라이언트(B)와 그 위의 StringRedisTemplate(C)이 모두 프록시를 거친다
 * - 연결 끊김: 프록시를 끈다. 열린 연결이 닫히고 새 연결은 거부된다(Redis 프로세스가 죽은 것과 비슷하다)
 * - 응답 없음: 연결은 살려 두고 앱 → Redis 방향의 데이터를 버린다(Redis가 멈춘 것과 비슷하다). 명령이 Redis에 닿지 않는다
 * - 데이터 유실: 발급 도중 Redis 컨테이너 안에서 FLUSHALL을 실행한다(복제 없는 페일오버로 데이터가 사라진 상황)
 * 발급 도중 장애는 50번째 요청이 출발할 때 넣는다. 그때는 아직 100장이 다 나가지 않아 발급 경쟁 한가운데다.
 * Redisson 설정은 application.yml을 따른다(처음 측정은 기본값: 응답 타임아웃 3초, 재시도 4회, 재시도 간격 1~2초). 결과는 이 값에 크게 좌우된다.
 * B·C는 Redis 호출이 실패하거나 서킷이 열려 있으면 DB 방식으로 우회한다(RedisFallbackGuard). 회차마다 우회 수와 서킷 상태 전이를 남기고,
 * 다음 회차가 닫힌 서킷에서 시작하도록 회차 끝에 서킷을 초기화한다.
 */
@EnabledIf(MeasureEnabled::class)
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(MySqlTestcontainersConfig::class, ToxiproxyRedisConfig::class)
class RedisFailureMeasurement(
    @Autowired private val fault: RedisFault,
    @Autowired private val redissonClient: RedissonClient,
    @Autowired private val redisTemplate: StringRedisTemplate,
    @Autowired private val redissonIssuer: RedissonLockCouponIssuer,
    @Autowired private val luaIssuer: RedisLuaCouponIssuer,
    @Autowired private val couponRepository: CouponRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
    @Autowired private val jdbcTemplate: JdbcTemplate,
    @Autowired private val redisCircuitBreaker: CircuitBreaker,
) : FunSpec({

    val userIdSeq = AtomicLong(40_000_000)
    val report = StringBuilder()
    val faultExecutor = Executors.newSingleThreadExecutor()

    // 회차마다 초기화하는 서킷 브레이커 관찰 값. 시각은 회차 시작 기준 ms
    var roundStartNanos = System.nanoTime()
    val notPermitted = AtomicLong()
    val redisErrors = AtomicLong()
    val circuitEvents = ConcurrentLinkedQueue<String>()
    fun sinceRoundStart() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - roundStartNanos)
    fun startRound() {
        redisCircuitBreaker.reset()
        notPermitted.set(0)
        redisErrors.set(0)
        circuitEvents.clear()
        roundStartNanos = System.nanoTime()
    }

    /** 장애를 풀고, 앱의 Redis 클라이언트가 명령에 다시 성공할 때까지 걸린 시간을 잰다 */
    fun restoreAndAwaitRecovery(): Long {
        fault.restore()
        val start = System.nanoTime()
        val deadline = start + TimeUnit.SECONDS.toNanos(60)
        while (System.nanoTime() < deadline) {
            if (runCatching { redisTemplate.hasKey("recovery-probe") }.isSuccess) {
                return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            }
            Thread.sleep(50)
        }
        error("장애를 푼 뒤 60초 안에 Redis 명령이 성공하지 않았다")
    }

    /** 요청마다 결과 갈래(예외면 바깥 예외 ← 근본 원인)별로 응답 시간을 모은다 */
    fun timed(timer: SegmentTimer, issue: (Int) -> IssueResult): (Int) -> IssueResult = { i ->
        val start = System.nanoTime()
        try {
            issue(i).also { timer.record("req:${it::class.simpleName}", System.nanoTime() - start) }
        } catch (e: Exception) {
            val root = generateSequence<Throwable>(e) { it.cause }.last()
            timer.record("req:ERROR:${e.javaClass.simpleName}<-${root.javaClass.simpleName}", System.nanoTime() - start)
            throw e
        }
    }

    /** 장애가 끝난 뒤 Redis와 DB를 직접 읽어 어긋남을 센다. Redis는 앱 클라이언트를 거치지 않고 컨테이너 안에서 읽는다 */
    fun stateReport(issuer: CouponIssuer, couponId: Long, issuedResponses: Int): String {
        val dbUsers = jdbcTemplate.queryForList("SELECT user_id FROM coupon_issue WHERE coupon_id = ?", Long::class.java, couponId).toSet()
        val issuedCount = couponRepository.findByIdOrNull(couponId)!!.issuedCount
        val lines = mutableListOf(
            "DB 발급 행 ${dbUsers.size}, issued_count $issuedCount, ISSUED 응답 $issuedResponses" +
                " → 발급됐는데 실패 응답 ${dbUsers.size - issuedResponses}건" +
                (if (dbUsers.size > 100) ", 초과 발급 ${dbUsers.size - 100}건" else "") +
                (if (issuedCount != dbUsers.size) ", issued_count와 행 수 어긋남 ${dbUsers.size - issuedCount}" else ""),
        )
        if (issuer === luaIssuer) {
            val redisUsers = fault.redisCli("SMEMBERS", RedisLuaCouponIssuer.issuedUsersKey(couponId))
                .lines().filter { it.isNotBlank() }.map { it.trim().toLong() }.toSet()
            lines += "Redis Set ${redisUsers.size}명: Redis에만 있음 ${(redisUsers - dbUsers).size}, DB에만 있음 ${(dbUsers - redisUsers).size}"
        }
        return lines.joinToString("\n") { "  $it" }
    }

    fun record(label: String, round: Int, issuer: CouponIssuer, couponId: Long, run: com.example.commerce.coupon.issue.ConcurrentRunResult, timer: SegmentTimer, recoveryMs: Long?) {
        report.appendLine("[$label] 회차 $round: ${run.elapsedMillis}ms, ${run.outcomes}")
        run.errorSamples.forEach { (type, sample) -> report.appendLine("  예외 $type: ${sample.take(200)}") }
        report.appendLine(timer.report())
        report.appendLine(stateReport(issuer, couponId, run.count(IssueResult.Issued::class)))
        if (recoveryMs != null) report.appendLine("  장애를 푼 뒤 Redis 명령 첫 성공까지 ${recoveryMs}ms")
        report.appendLine(
            "  DB 우회 ${notPermitted.get() + redisErrors.get()}건(서킷 열림 ${notPermitted.get()} + Redis 호출 실패 ${redisErrors.get()}), " +
                "끝난 뒤 서킷 ${redisCircuitBreaker.state}, 사건 ${circuitEvents.toList()}",
        )
    }

    val targets = listOf("B" to redissonIssuer, "C" to luaIssuer)

    beforeSpec {
        val config = (redissonClient as Redisson).config.useSingleServer()
        report.appendLine(
            "Redisson 설정: timeout ${config.timeout}ms, retryAttempts ${config.retryAttempts}, retryDelay ${config.retryDelay}, " +
                "connectTimeout ${config.connectTimeout}ms, reconnectionDelay ${config.reconnectionDelay}, pingConnectionInterval ${config.pingConnectionInterval}ms",
        )
        val cb = redisCircuitBreaker.circuitBreakerConfig
        report.appendLine(
            "서킷: window ${cb.slidingWindowSize}, minimumCalls ${cb.minimumNumberOfCalls}, failureRate ${cb.failureRateThreshold}%, " +
                "open 대기 ${cb.waitIntervalFunctionInOpenState.apply(1)}ms, halfOpen 허용 ${cb.permittedNumberOfCallsInHalfOpenState}",
        )
        redisCircuitBreaker.eventPublisher
            .onCallNotPermitted { notPermitted.incrementAndGet() }
            .onError { redisErrors.incrementAndGet() }
            .onStateTransition { circuitEvents += "${sinceRoundStart()}ms ${it.stateTransition}" }
    }

    targets.forEach { (name, issuer) ->
        RedisFault.Mode.entries.forEach { mode ->
            test("$name: 발급 전부터 Redis ${mode.label}") {
                repeat(ROUNDS) { r ->
                    val couponId = couponRepository.save(Coupon(name = "$name 전부터 ${mode.label} $r", totalQuantity = 100)).id!!
                    val baseUserId = userIdSeq.getAndAdd(1_000)
                    val timer = SegmentTimer()
                    startRound()
                    fault.inject(mode)
                    // 32스레드가 한 건씩만 보낸다. 요청마다 타임아웃·재시도를 다 거치므로 1,000건이면 수 분이 걸린다
                    val run = RequestRunner.THREADS.run(BEFORE_REQUESTS, timed(timer) { i -> issuer.issue(couponId, baseUserId + i) })
                    val recoveryMs = restoreAndAwaitRecovery()
                    record("$name 전부터 ${mode.label}", r + 1, issuer, couponId, run, timer, recoveryMs)
                }
            }

            test("$name: 발급 도중 Redis ${mode.label} ${OUTAGE_SECONDS}초") {
                repeat(ROUNDS) { r ->
                    val couponId = couponRepository.save(Coupon(name = "$name 도중 ${mode.label} $r", totalQuantity = 100)).id!!
                    val baseUserId = userIdSeq.getAndAdd(1_000)
                    val timer = SegmentTimer()
                    var outage: Future<*>? = null
                    startRound()
                    val run = RequestRunner.THREADS.run(
                        1_000,
                        timed(timer) { i ->
                            if (i == TRIGGER_INDEX) {
                                outage = faultExecutor.submit {
                                    fault.inject(mode)
                                    circuitEvents += "${sinceRoundStart()}ms 장애 시작"
                                    Thread.sleep(TimeUnit.SECONDS.toMillis(OUTAGE_SECONDS))
                                    fault.restore()
                                    circuitEvents += "${sinceRoundStart()}ms 장애 끝"
                                }
                            }
                            issuer.issue(couponId, baseUserId + i)
                        },
                    )
                    outage!!.get()
                    val recoveryMs = restoreAndAwaitRecovery()
                    record("$name 도중 ${mode.label} ${OUTAGE_SECONDS}초", r + 1, issuer, couponId, run, timer, recoveryMs)
                }
            }
        }

        test("$name: 발급 도중 Redis 데이터 유실(FLUSHALL)") {
            repeat(ROUNDS) { r ->
                val couponId = couponRepository.save(Coupon(name = "$name 도중 유실 $r", totalQuantity = 100)).id!!
                val baseUserId = userIdSeq.getAndAdd(1_000)
                val timer = SegmentTimer()
                var flush: Future<*>? = null
                startRound()
                val run = RequestRunner.THREADS.run(
                    1_000,
                    timed(timer) { i ->
                        if (i == TRIGGER_INDEX) flush = faultExecutor.submit { fault.redisCli("FLUSHALL") }
                        issuer.issue(couponId, baseUserId + i)
                    },
                )
                flush!!.get()
                record("$name 도중 유실", r + 1, issuer, couponId, run, timer, recoveryMs = null)
            }
        }
    }

    afterSpec {
        faultExecutor.shutdownNow()
        println(report)
        File("build/measure/redis-failure.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
    }
}) {
    companion object {
        private const val ROUNDS = 3
        private const val BEFORE_REQUESTS = 32
        private const val TRIGGER_INDEX = 50
        private const val OUTAGE_SECONDS = 10L
    }
}

/**
 * Redis 컨테이너 앞에 Toxiproxy를 두고, 앱이 프록시 주소로 접속하게 한다.
 * 두 컨테이너는 같은 Docker 네트워크에 두고 프록시가 네트워크 별칭(redis:6379)으로 Redis에 붙는다.
 */
@TestConfiguration(proxyBeanMethods = false)
class ToxiproxyRedisConfig {
    @Bean
    fun redisFault(): RedisFault = RedisFault.start()

    /** Redisson 스타터가 읽는 접속 정보. @ServiceConnection 대신 프록시 주소를 직접 준다 */
    @Bean
    fun redisConnectionDetails(fault: RedisFault): DataRedisConnectionDetails = object : DataRedisConnectionDetails {
        override fun getStandalone(): DataRedisConnectionDetails.Standalone = DataRedisConnectionDetails.Standalone.of(fault.host, fault.port)
    }
}

class RedisFault private constructor(
    private val network: Network,
    private val redis: GenericContainer<*>,
    private val toxiproxy: ToxiproxyContainer,
    private val proxy: Proxy,
) : DisposableBean {
    enum class Mode(val label: String) {
        CUT("연결 끊김"),
        BLACKHOLE("응답 없음"),
    }

    val host: String get() = toxiproxy.host
    val port: Int get() = toxiproxy.getMappedPort(PROXY_PORT)

    fun inject(mode: Mode) {
        when (mode) {
            Mode.CUT -> proxy.disable()
            // timeout 0: 연결을 닫지 않고, 토식을 지울 때까지 그 방향의 데이터를 버린다
            Mode.BLACKHOLE -> proxy.toxics().timeout(BLACKHOLE_TOXIC, ToxicDirection.UPSTREAM, 0)
        }
    }

    fun restore() {
        proxy.toxics().all.forEach { it.remove() }
        if (!proxy.isEnabled) proxy.enable()
    }

    /** 앱 클라이언트를 거치지 않고 컨테이너 안의 redis-cli로 실행한다 */
    fun redisCli(vararg args: String): String {
        val result = redis.execInContainer("redis-cli", *args)
        check(result.exitCode == 0) { "redis-cli ${args.joinToString(" ")} 실패: ${result.stderr}" }
        return result.stdout
    }

    override fun destroy() {
        toxiproxy.stop()
        redis.stop()
        network.close()
    }

    companion object {
        private const val PROXY_PORT = 8666
        private const val BLACKHOLE_TOXIC = "blackhole"

        fun start(): RedisFault {
            val network = Network.newNetwork()
            val redis = GenericContainer("redis:7.4-alpine").withNetwork(network).withNetworkAliases("redis").withExposedPorts(6379)
            val toxiproxy = ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.12.0").withNetwork(network)
            redis.start()
            toxiproxy.start()
            val proxy = ToxiproxyClient(toxiproxy.host, toxiproxy.controlPort).createProxy("redis", "0.0.0.0:$PROXY_PORT", "redis:6379")
            return RedisFault(network, redis, toxiproxy, proxy)
        }
    }
}
