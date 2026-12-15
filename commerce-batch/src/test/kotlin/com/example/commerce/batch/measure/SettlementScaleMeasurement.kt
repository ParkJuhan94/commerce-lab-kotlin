package com.example.commerce.batch.measure

import com.example.commerce.MutableClock
import com.example.commerce.MutableClockConfig
import com.example.commerce.batch.BatchScenario
import com.example.commerce.batch.settlement.SellerPartitionMethod
import io.kotest.core.annotation.Condition
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.Spec
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import org.springframework.batch.core.BatchStatus
import org.springframework.batch.core.job.JobExecution
import org.springframework.batch.core.step.StepExecution
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.time.Duration
import java.time.LocalDate
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.hours
import org.testcontainers.mysql.MySQLContainer

/** `-Pmeasure`일 때만 돈다(labs·api의 MeasureEnabled와 같은 시스템 속성) */
class SettlementMeasureEnabled : Condition {
    override fun evaluate(kclass: KClass<out Spec>): Boolean = System.getProperty("coupon.measure") == "true"
}

/** 측정용 MySQL: 버퍼 풀을 `-Pbufferpool`로 바꾼다(기본 128M = 이미지 기본값) */
@TestConfiguration(proxyBeanMethods = false)
class MeasureMySqlConfig {
    @Bean
    @ServiceConnection
    fun mysql(): MySQLContainer =
        MySQLContainer("mysql:8.4").withCommand("--innodb-buffer-pool-size=${System.getProperty("settlement.measure.bufferpool") ?: "128M"}")
}

private fun StepExecution.millis(): Long = Duration.between(startTime, endTime).toMillis()

/**
 * 일 정산 규모 측정: 판매자 1만 명, 정산일(12/15) 대상 원장 100만 줄을 방식별로 정산하고 처리 시간과 결과 일치를 본다.
 *
 * - 분포(`-Pdist`): uniform = 판매자마다 100줄. skewed = 판매자 id 1~100(1%)이 50만 줄(5,000줄씩), 나머지 9,900명이 50만 줄.
 *   큰 판매자를 작은 id에 둔다(먼저 가입한 판매자가 크다고 보고). id 같은 너비 파티션에서는 첫 범위에 몰린다
 * - 원장: 5%는 환불(−5,000, 수수료 −500), 나머지 판매(10,000, 수수료 1,000). 환불은 `(n div 7) % 20`으로 고른다
 *   (`n % 20`이면 판매자 주기 10,000·100과 맞물려 판매자의 5%가 전부 환불이 되고 나머지는 환불이 없었다). id % 100 = 50인 판매자(1%)는 전부 환불이라 이월이 생긴다.
 *   id % 50 = 7인 판매자(2%)는 미리 소멸 안 된 이월 30,000원을 갖고 시작한다
 * - 방식(`-Pcases`): chunk(`dailySettlementJob`, chunk 크기는 `-Pchunk`) · sql(`dailySettlementSqlJob`) · `ID_RANGE:4` 같은 파티션 Job
 * - 방식마다 원장·이월·정산을 다시 시드해 같은 상태에서 시작하고, 정산·이월 결과를 분포의 첫 방식과 행 단위로 비교한다
 */
@EnabledIf(SettlementMeasureEnabled::class)
@ApplyExtension(SpringExtension::class)
@SpringBootTest(
    properties = [
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.batch.job.enabled=false",
        "commerce.batch.chunk-size=\${settlement.measure.chunk:100}",
        // 파티션 8개 + 메타 테이블 갱신
        "spring.datasource.hikari.maximum-pool-size=20",
        "commerce.batch.ledger-marking=\${settlement.measure.marking:ENTITY}",
        // 앱 기본값은 1000(application.yml). -Pjdbcbatch=0이면 JDBC 배치 없음(PR5 앞 회차의 기준선)
        "spring.jpa.properties.hibernate.jdbc.batch_size=\${settlement.measure.jdbcbatch:1000}",
    ],
)
@Import(MeasureMySqlConfig::class, MutableClockConfig::class)
class SettlementScaleMeasurement(
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val scenario: BatchScenario,
    @Autowired private val clock: MutableClock,
) : FunSpec({
    val settlementDate = LocalDate.of(2026, 12, 15)
    val chunkSize = System.getProperty("settlement.measure.chunk") ?: "100"
    val condition = listOf(
        "chunk=$chunkSize",
        "marking=${System.getProperty("settlement.measure.marking") ?: "ENTITY"}",
        "jdbcbatch=${System.getProperty("settlement.measure.jdbcbatch") ?: "1000"}",
        "bufferpool=${System.getProperty("settlement.measure.bufferpool") ?: "128M"}",
        "heap=${Runtime.getRuntime().maxMemory() / 1024 / 1024}MB",
    ).joinToString(" ")
    val dists = (System.getProperty("settlement.measure.dist") ?: "uniform,skewed").split(",")
    val cases = (System.getProperty("settlement.measure.cases") ?: "chunk,sql,ID_RANGE:2,ID_RANGE:4,ID_RANGE:8,LEDGER_COUNT:2,LEDGER_COUNT:4,LEDGER_COUNT:8").split(",")

    fun timed(label: String, block: () -> Unit) {
        val t = System.nanoTime()
        block()
        println("MEASURE seed [$label] ${(System.nanoTime() - t) / 1_000_000} ms")
    }

    beforeSpec {
        println("MEASURE condition [$condition] innodb_buffer_pool_size ${jdbc.queryForObject("select @@innodb_buffer_pool_size", Long::class.java)}")
        jdbc.execute("create table digits (d int primary key)")
        jdbc.execute("insert into digits values (0),(1),(2),(3),(4),(5),(6),(7),(8),(9)")
        jdbc.execute(
            """
            insert into seller (id, name)
            select n + 1, concat('판매자', n + 1) from (select a.d * 1000 + b.d * 100 + c.d * 10 + e.d n from digits a, digits b, digits c, digits e) x
            """.trimIndent(),
        )
        jdbc.execute("insert into category (id, name, commission_rate_bp) values (1, '가전', 1000), (2, '식품', 1000), (3, '패션', 1000)")
    }

    /** 원장 100만 줄 + 시작 이월을 새로 깔고 정산을 비운다 */
    fun seed(dist: String) {
        val seller = when (dist) {
            "uniform" -> "n % 10000 + 1"
            "skewed" -> "case when n < 500000 then n % 100 + 1 else 101 + (n - 500000) % 9900 end"
            else -> error("분포: $dist")
        }
        timed("$dist truncate") {
            listOf("settlement", "seller_carry_over", "settlement_ledger_entry").forEach { jdbc.execute("truncate table $it") }
        }
        timed("$dist ledger 1,000,000") {
            jdbc.execute(
                """
                insert into settlement_ledger_entry (event_id, order_id, order_item_id, seller_id, category_id, type, amount,
                                                     commission_rate_bp, commission_amount, occurred_at, recorded_at, settleable_date, settlement_id)
                select n + 1, n + 1, n + 1, s, n % 3 + 1,
                       if(r, 'REFUND', 'SALE'), if(r, -5000, 10000), 1000, if(r, -500, 1000),
                       '2026-12-13 10:00:00', '2026-12-13 10:00:01', '2026-12-14', null
                from (
                    select n, s, (s % 100 = 50 or (n div 7) % 20 = 19) r
                    from (
                        select n, $seller s
                        from (select a.d * 100000 + b.d * 10000 + c.d * 1000 + e.d * 100 + f.d * 10 + g.d n
                              from digits a, digits b, digits c, digits e, digits f, digits g) x
                    ) y
                ) z
                """.trimIndent(),
            )
        }
        jdbc.execute(
            """
            insert into seller_carry_over (seller_id, amount, origin_settlement_id, created_at)
            select id, 30000, 1000000000 + id, '2026-12-14 00:30:00' from seller where id % 50 = 7
            """.trimIndent(),
        )
        timed("$dist analyze") { jdbc.execute("analyze table settlement_ledger_entry, seller_carry_over") }
    }

    fun snapshot(): List<List<Map<String, Any?>>> = listOf(
        jdbc.queryForList(
            """
            select seller_id, sale_amount, refund_amount, commission_amount, entry_count, carry_over_in, payout_amount, carry_over_out, payout_date
            from settlement where settlement_date = ? order by seller_id
            """.trimIndent(),
            settlementDate,
        ),
        jdbc.queryForList(
            """
            select c.seller_id, c.amount, c.origin_settlement_id >= 1000000000 seeded, k.seller_id consumed_by
            from seller_carry_over c left join settlement k on k.id = c.consumed_settlement_id
            order by c.seller_id, c.amount
            """.trimIndent(),
        ),
    )

    fun run(case: String): JobExecution = when {
        case == "chunk" -> scenario.settle(settlementDate)
        case == "sql" -> scenario.settleSql(settlementDate)
        else -> case.split(":").let { (method, grid) -> scenario.settlePartitioned(settlementDate, grid.toInt(), SellerPartitionMethod.valueOf(method)) }
    }

    /** 직전 회차의 힙 최고 사용량(MB)을 돌려주고 다음 회차를 위해 초기화한다 */
    fun heapPeakMb(): Long {
        val pools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }
        val peak = pools.sumOf { it.peakUsage.used }
        pools.forEach { it.resetPeakUsage() }
        return peak / 1024 / 1024
    }

    fun report(dist: String, case: String, execution: JobExecution) {
        val steps = execution.stepExecutions
        val job = Duration.between(execution.startTime, execution.endTime).toMillis()
        val main = steps.first { !it.stepName.startsWith("dailySettlementWorkerStep") && it.stepName != "settlementReconciliationStep" }
        val recon = steps.first { it.stepName == "settlementReconciliationStep" }
        println("MEASURE run [$dist $condition $case] job ${job} ms, ${main.stepName} ${main.millis()} ms, reconciliation ${recon.millis()} ms, commits ${main.commitCount}, heap peak ${heapPeakMb()} MB")
        steps.filter { it.stepName.startsWith("dailySettlementWorkerStep") }.sortedBy { it.executionContext.getLong("minSellerId") }.forEach {
            val min = it.executionContext.getLong("minSellerId")
            val max = it.executionContext.getLong("maxSellerId")
            val entries = jdbc.queryForObject(
                "select coalesce(sum(entry_count), 0) from settlement where settlement_date = ? and seller_id between ? and ?",
                Long::class.java, settlementDate, min, max,
            )
            println("MEASURE partition [$dist $case] sellers $min..$max read ${it.readCount} ledger $entries took ${it.millis()} ms")
        }
    }

    // Kotest 기본 제한 시간(테스트당 10분)을 넘는다. 넘겨도 회차는 끝까지 돌지만 테스트가 실패로 끝난다
    test("방식별 일 정산 처리 시간과 결과 일치").config(timeout = 6.hours) {
        clock.set(settlementDate.atTime(0, 30))
        for (dist in dists) {
            var baseline: List<List<Map<String, Any?>>>? = null
            for (case in cases) {
                seed(dist)
                System.gc()
                heapPeakMb()
                val execution = run(case)
                execution.status shouldBe BatchStatus.COMPLETED
                report(dist, case, execution)
                jdbc.queryForObject("select count(*) from settlement_ledger_entry where settlement_id is null", Long::class.java) shouldBe 0
                val result = snapshot()
                if (baseline == null) baseline = result else result shouldBe baseline
                println("MEASURE check [$dist $case] settlements ${result[0].size}, carry-overs ${result[1].size}, same as first case")
            }
        }
    }
})
