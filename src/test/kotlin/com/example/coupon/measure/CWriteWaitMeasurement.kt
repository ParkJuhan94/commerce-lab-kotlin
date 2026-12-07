package com.example.coupon.measure

import com.example.coupon.MySqlTestcontainersConfig
import com.example.coupon.RedisTestcontainersConfig
import com.example.coupon.domain.Coupon
import com.example.coupon.domain.CouponIssueRepository
import com.example.coupon.domain.CouponRepository
import com.example.coupon.issue.CouponIssueWriter
import com.example.coupon.issue.RedisLuaCouponIssuer
import com.example.coupon.issue.RequestRunner
import com.example.coupon.issue.TransactionalCouponIssueWriter
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.metrics.IMetricsTracker
import com.zaxxer.hikari.metrics.MetricsTrackerFactory
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.transaction.PlatformTransactionManager
import org.testcontainers.mysql.MySQLContainer
import java.io.File
import java.sql.DriverManager
import java.sql.Statement
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/**
 * C의 DB 쓰기(발급 100건, 건당 p50 43~59ms)가 어디서 기다리는지 나눈다. "B·C 구간별 시간"에서 남긴 미확인 항목이다.
 * - 커넥션 풀 대기: 풀은 앱 안에 있어 MySQL이 볼 수 없다. Hikari가 커넥션을 내줄 때 부르는 메트릭 트래커로 잰다
 * - 서버 안의 시간: performance_schema의 문장 이력(events_statements_history_long)에서 문장별 실행 시간(TIMER_WAIT)과
 *   락 대기 시간(LOCK_TIME)을 읽는다. 8.0.28부터 LOCK_TIME에 InnoDB 행 락 대기가 들어가는지 Innodb_row_lock_time 증가분과 대조한다
 * - 나머지(쓰기 시간 - 풀 대기 - 서버 시간)는 앱·JDBC·네트워크 몫이다
 * 풀 크기만 다른 두 스펙(10·32)으로 돌려, 풀 대기를 없앴을 때 처리 시간이 줄어드는지 대기가 행 락으로 옮겨 갈 뿐인지 본다.
 */
abstract class CWriteWaitMeasurement(
    poolSize: Int,
    mysql: MySQLContainer,
    dataSource: DataSource,
    redisConnectionFactory: RedisConnectionFactory,
    transactionManager: PlatformTransactionManager,
    couponRepository: CouponRepository,
    couponIssueRepository: CouponIssueRepository,
) : FunSpec({

    val label = "C 풀 $poolSize"
    val userIdSeq = AtomicLong(30_000_000L + poolSize * 100_000L)
    val report = StringBuilder()

    fun <T> asRoot(block: (Statement) -> T): T =
        DriverManager.getConnection(mysql.jdbcUrl, "root", mysql.password).use { connection -> connection.createStatement().use(block) }

    fun rowLockStatus(): Map<String, Long> = asRoot { statement ->
        statement.executeQuery("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_%'").use { rows ->
            buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2).toLong()) }
        }
    }

    /** 이번 회차에 앱 계정 커넥션이 실행한 문장. 측정용 root 커넥션의 조회는 빠진다 */
    fun appStatements(): List<ServerStatement> = asRoot { statement ->
        statement.executeQuery(
            """
            SELECT COALESCE(h.DIGEST_TEXT, h.SQL_TEXT, h.EVENT_NAME), h.TIMER_WAIT, h.LOCK_TIME
            FROM performance_schema.events_statements_history_long h
            JOIN performance_schema.threads t ON t.THREAD_ID = h.THREAD_ID
            WHERE t.PROCESSLIST_USER = '${mysql.username}'
            """.trimIndent(),
        ).use { rows ->
            buildList { while (rows.next()) add(ServerStatement(statementKind(rows.getString(1)), rows.getLong(2), rows.getLong(3))) }
        }
    }

    fun historyRows(): Long = asRoot { statement ->
        statement.executeQuery("SELECT COUNT(*) FROM performance_schema.events_statements_history_long").use { it.next(); it.getLong(1) }
    }

    test("$label: 발급 100건의 DB 쓰기를 풀 대기·행 락 대기·서버 실행으로 나누기") {
        val hikari = dataSource.unwrap(HikariDataSource::class.java)
        hikari.maximumPoolSize shouldBe poolSize
        // Hikari는 최소 유휴 수(기본값 = 최대 크기)까지 커넥션을 뒤에서 천천히 채운다. 다 차기 전에 재면 풀 32에도
        // "새 커넥션 만드는 시간"이 풀 대기로 잡혀(첫 실행에서 회차 1·2만 p50 22ms·2ms, 회차 3은 0ms) 풀 크기 비교가 흐려진다
        withTimeout(30_000) { while (hikari.hikariPoolMXBean.totalConnections < poolSize) delay(100) }

        // 문장 이력(history_long) 수집은 기본으로 꺼져 있다. 동적 설정이라 컨테이너를 따로 띄우지 않고 root로 켠다
        val historySize = asRoot { statement ->
            statement.executeUpdate("UPDATE performance_schema.setup_consumers SET ENABLED = 'YES' WHERE NAME = 'events_statements_history_long'")
            statement.executeQuery("SELECT @@performance_schema_events_statements_history_long_size").use { it.next(); it.getLong(1) }
        }
        report.appendLine("[$label] events_statements_history_long 크기 $historySize")

        repeat(ROUNDS + 1) { round ->
            val timer = SegmentTimer()
            val writer = TransactionalCouponIssueWriter(couponRepository, couponIssueRepository, TimedTransactionTemplate(transactionManager, timer))
            val timedWriter = CouponIssueWriter { couponId, userId ->
                timer.time("db:write") { PoolAcquireTracker.duringWrite { writer.write(couponId, userId) } }
            }
            val issuer = RedisLuaCouponIssuer(timedStringRedisTemplate(redisConnectionFactory, timer), couponRepository, timedWriter)
            val couponId = couponRepository.save(Coupon(name = "$label 쓰기 대기 측정 $round", totalQuantity = 100)).id!!
            val baseUserId = userIdSeq.getAndAdd(1_000)

            asRoot { it.execute("TRUNCATE TABLE performance_schema.events_statements_history_long") }
            val lockBefore = rowLockStatus()
            PoolAcquireTracker.timer = timer
            val run = try {
                RequestRunner.THREADS.run(1_000) { i -> issuer.issue(couponId, baseUserId + i) }
            } finally {
                PoolAcquireTracker.timer = null
            }
            val lockAfter = rowLockStatus()
            val rows = historyRows()
            val statements = appStatements()

            couponIssueRepository.countByCouponId(couponId) shouldBe 100L
            if (round == 0) return@repeat // 워밍업 회차는 버린다

            check(rows < historySize) { "문장 이력이 넘쳐 앞부분이 지워졌을 수 있다: $rows / $historySize" }
            report.appendLine("[$label] 회차 $round: 1,000명 ${run.elapsedMillis}ms, ${run.outcomes}")
            report.appendLine(timer.report())

            report.appendLine("  서버 문장 (앱 계정, ${statements.size}건)")
            val byKind = statements.groupBy { it.kind }.toSortedMap()
            byKind.forEach { (kind, list) ->
                val waits = list.map { it.timerWaitPs }.sorted()
                val locks = list.map { it.lockTimePs }.sorted()
                report.appendLine(
                    "    %-28s n=%4d  실행 합 %8.1fms  p50 %6.2f  p95 %6.2f | 락 대기 합 %8.1fms  p50 %6.2f  p95 %6.2f".format(
                        kind, list.size, waits.sum() / PS_PER_MS, waits.p(0.5), waits.p(0.95), locks.sum() / PS_PER_MS, locks.p(0.5), locks.p(0.95),
                    ),
                )
            }

            val rowLockMs = lockAfter.getValue("Innodb_row_lock_time") - lockBefore.getValue("Innodb_row_lock_time")
            val rowLockWaits = lockAfter.getValue("Innodb_row_lock_waits") - lockBefore.getValue("Innodb_row_lock_waits")
            val updateLockMs = byKind["UPDATE coupon"].orEmpty().sumOf { it.lockTimePs } / PS_PER_MS
            report.appendLine("  Innodb_row_lock_time 증가 ${rowLockMs}ms, 대기 ${rowLockWaits}회 (UPDATE coupon LOCK_TIME 합 %.1fms와 대조)".format(updateLockMs))

            // 쓰기 한 건의 시간을 몫으로 나눈다. 서버 문장 중 쓰기 밖(첫 요청의 총수량 SELECT)은 몇 건뿐이라 함께 둔다
            val writeMs = timer.sumMillis("db:write")
            val poolMs = timer.sumMillis("pool:acquire")
            val serverLockMs = statements.sumOf { it.lockTimePs } / PS_PER_MS
            val serverExecMs = statements.sumOf { it.timerWaitPs - it.lockTimePs } / PS_PER_MS
            val restMs = writeMs - poolMs - serverLockMs - serverExecMs
            fun share(ms: Double) = "%.1fms (%.0f%%)".format(ms, ms / writeMs * 100)
            report.appendLine(
                "  DB 쓰기 합 %.1fms = 풀 대기 %s + 서버 락 대기 %s + 서버 실행 %s + 나머지(앱·JDBC·네트워크) %s".format(
                    writeMs, share(poolMs), share(serverLockMs), share(serverExecMs), share(restMs),
                ),
            )
        }
    }

    afterSpec {
        println(report)
        File("build/measure/c-write-wait-pool$poolSize.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
    }
}) {
    companion object {
        private const val ROUNDS = 3
        private const val PS_PER_MS = 1e9
    }
}

@EnabledIf(MeasureEnabled::class)
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop", "spring.datasource.hikari.maximum-pool-size=10"])
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class, HikariAcquireTrackerConfig::class)
class CWriteWaitPool10Measurement(
    @Autowired mysql: MySQLContainer,
    @Autowired dataSource: DataSource,
    @Autowired redisConnectionFactory: RedisConnectionFactory,
    @Autowired transactionManager: PlatformTransactionManager,
    @Autowired couponRepository: CouponRepository,
    @Autowired couponIssueRepository: CouponIssueRepository,
) : CWriteWaitMeasurement(10, mysql, dataSource, redisConnectionFactory, transactionManager, couponRepository, couponIssueRepository)

/** 풀을 스레드 수(32)만큼 늘려 풀 대기를 없앤 대조군 */
@EnabledIf(MeasureEnabled::class)
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop", "spring.datasource.hikari.maximum-pool-size=32"])
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class, HikariAcquireTrackerConfig::class)
class CWriteWaitPool32Measurement(
    @Autowired mysql: MySQLContainer,
    @Autowired dataSource: DataSource,
    @Autowired redisConnectionFactory: RedisConnectionFactory,
    @Autowired transactionManager: PlatformTransactionManager,
    @Autowired couponRepository: CouponRepository,
    @Autowired couponIssueRepository: CouponIssueRepository,
) : CWriteWaitMeasurement(32, mysql, dataSource, redisConnectionFactory, transactionManager, couponRepository, couponIssueRepository)

/** 문장 이력 한 줄. 시간 단위는 performance_schema 그대로 피코초 */
data class ServerStatement(val kind: String, val timerWaitPs: Long, val lockTimePs: Long)

/** "UPDATE `coupon` SET ..." → "UPDATE coupon", "INSERT INTO `coupon_issue` ..." → "INSERT coupon_issue", "COMMIT" → "COMMIT" */
fun statementKind(digest: String): String {
    val words = digest.replace("`", "").trim().split(Regex("\\s+"))
    val verb = words.first().uppercase()
    val table = when (verb) {
        "UPDATE" -> words.getOrNull(1)
        "INSERT" -> words.getOrNull(2)
        "SELECT" -> words.getOrNull(words.indexOfFirst { it.equals("FROM", ignoreCase = true) } + 1)?.takeIf { "FROM" in digest.uppercase() }
        "SET" -> words.getOrNull(1)
        else -> null
    }
    return listOfNotNull(verb, table).joinToString(" ")
}

private fun List<Long>.p(q: Double): Double = if (isEmpty()) 0.0 else this[((size - 1) * q).toInt()] / 1e9

/**
 * Hikari가 커넥션을 내줄 때마다 대기 시간을 알려 준다. 발급 쓰기 안에서 빌린 것만 센다(첫 요청의 총수량 조회 등은 뺀다).
 * 풀은 처음 커넥션을 빌릴 때 시작되고 그 뒤에는 트래커를 바꿀 수 없어, 빈 초기화 직후에 끼운다.
 */
object PoolAcquireTracker : IMetricsTracker {
    @Volatile
    var timer: SegmentTimer? = null
    private val inWrite = ThreadLocal<Boolean>()

    fun <T> duringWrite(block: () -> T): T {
        inWrite.set(true)
        try {
            return block()
        } finally {
            inWrite.remove()
        }
    }

    override fun recordConnectionAcquiredNanos(elapsedAcquiredNanos: Long) {
        if (inWrite.get() == true) timer?.record("pool:acquire", elapsedAcquiredNanos)
    }

    override fun recordConnectionTimeout() {
        timer?.record("pool:timeout", 0)
    }
}

@TestConfiguration(proxyBeanMethods = false)
class HikariAcquireTrackerConfig {
    companion object {
        @JvmStatic
        @Bean
        fun hikariAcquireTracker(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
                if (bean is HikariDataSource) bean.metricsTrackerFactory = MetricsTrackerFactory { _, _ -> PoolAcquireTracker }
                return bean
            }
        }
    }
}
