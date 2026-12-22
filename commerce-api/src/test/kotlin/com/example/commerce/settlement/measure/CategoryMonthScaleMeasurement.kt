package com.example.commerce.settlement.measure

import com.example.commerce.settlement.query.CategoryMonthlyCondition
import com.example.commerce.settlement.query.CategoryMonthlySettlement
import com.example.commerce.settlement.query.SettlementPeriod
import com.example.commerce.settlement.query.SettlementQueryRepository
import io.kotest.core.annotation.Condition
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.Spec
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.testcontainers.mysql.MySQLContainer
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.hours

/** `-Pmonthscale` 값: `all`(기본) 또는 `seller`(판매자 한 명 조회만) */
private val monthScale: String? = System.getProperty("settlement.measure.monthscale")

/** 원장 3,100만 줄(디스크 약 10GB)을 깔아서 `-Pmeasure`와 따로 `-Pmonthscale`일 때만 돈다 */
class MonthScaleEnabled : Condition {
    override fun evaluate(kclass: KClass<out Spec>): Boolean = monthScale != null
}

/** 버퍼 풀은 3GB로 시작해 측정 중에 바꾼다(`set global`이라 root). `seller`는 1GB만 쓴다. binlog는 읽기 측정과 무관해서 꺼 디스크를 아낀다 */
@TestConfiguration(proxyBeanMethods = false)
class MonthScaleMySqlConfig {
    @Bean
    @ServiceConnection
    fun mysql(): MySQLContainer = MySQLContainer("mysql:8.4").withUsername("root")
        .withCommand("--innodb-buffer-pool-size=${if (monthScale == "seller") "1G" else "3G"}", "--skip-log-bin", "--innodb-redo-log-capacity=2G", "--innodb-flush-log-at-trx-commit=2")
}

/**
 * 한 달 원장 3,100만 줄(판매자 1만 × 31일 × 하루 100줄)에서 카테고리×월 조회. 월 요약 테이블이 필요한지 판단한다(기준: 1초 초과면 필요, 사용자 선택).
 *
 * 비교: 지금 쿼리 · 집계 칼럼까지 담은 커버링 인덱스 · 일×카테고리 요약 테이블 시제품. 뒤의 둘은 이 스펙 안에서만 만든다.
 * 한 달치만 깔면 그 달이 테이블 전체라 옵티마이저가 전체 스캔을 고를 수 있다. 이력이 쌓인 운영에서는 전체 스캔이 이력만큼 늘어나므로
 * 정산일 → 원장 인덱스로 순서를 고정한 쿼리도 함께 잰다(이력 길이와 무관하게 그 달치만 읽는다).
 */
@EnabledIf(MonthScaleEnabled::class)
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop", "commerce.outbox.relay.enabled=false"])
@Import(MonthScaleMySqlConfig::class)
class CategoryMonthScaleMeasurement(
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val queries: SettlementQueryRepository,
) : FunSpec({
    val firstDay = LocalDate.of(2026, 12, 1)
    val days = 31
    val december = SettlementPeriod(YearMonth.of(2026, 12), YearMonth.of(2026, 12))
    val wide = "idx_ledger_settlement_seller"
    val covering = "idx_tmp_ledger_category_cover"
    val month = "s.settlement_date between '2026-12-01' and '2026-12-31'"
    val lastDay = "s.settlement_date between '2026-12-31' and '2026-12-31'"

    fun <T> clock(block: () -> T): Pair<T, Long> {
        val t = System.nanoTime()
        val result = block()
        return result to (System.nanoTime() - t) / 1_000_000
    }

    /** 워밍업 1회 뒤 [reps]회 */
    fun measure(label: String, reps: Int = 3, block: () -> Unit) {
        val pool = jdbc.queryForObject("select @@innodb_buffer_pool_size div 1048576", Long::class.java)
        val warmup = clock(block).second
        val ms = (1..reps).map { clock(block).second }
        println("MEASURE time ${LocalTime.now().withNano(0)} [pool=${pool}MB $label] median ${ms.sorted()[reps / 2]} ms, all $ms, warmup $warmup")
    }

    /** 리포지토리 쿼리와 같은 집계. [index]를 주면 정산일 → 그 인덱스로 원장 순서를 고정한다 */
    fun category(range: String, index: String? = null): String {
        val hint = index?.let { "/*+ JOIN_ORDER(s, l) INDEX(l $it) */" } ?: ""
        return """
            select $hint c.id, c.name, year(s.settlement_date) y, month(s.settlement_date) m, count(l.id) entry_count,
                   sum(case when l.type = 'SALE' then l.amount else 0 end) sale_amount,
                   sum(case when l.type = 'REFUND' then l.amount else 0 end) refund_amount, sum(l.commission_amount) commission_amount
            from settlement_ledger_entry l join settlement s on s.id = l.settlement_id join category c on c.id = l.category_id
            where $range
            group by c.id, c.name, year(s.settlement_date), month(s.settlement_date)
            order by y, m, c.id
        """.trimIndent()
    }

    fun rows(sql: String): List<CategoryMonthlySettlement> = jdbc.query(sql) { rs, _ ->
        CategoryMonthlySettlement(
            rs.getLong(1), rs.getString(2), YearMonth.of(rs.getInt(3), rs.getInt(4)), rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8),
        )
    }

    fun explain(label: String, sql: String) =
        println("MEASURE explain [$label]\n${jdbc.queryForList("explain analyze $sql", String::class.java).joinToString("\n")}\n")

    fun resizePool(gb: Int) {
        val targetPages = gb * 1024L * 1024 / 16
        jdbc.execute("set global innodb_buffer_pool_size = ${gb * 1024L * 1024 * 1024}")
        // 크기 변경은 비동기라 실제 페이지 수가 목표의 5% 안에 들 때까지 기다린다
        val (_, ms) = clock {
            while (true) {
                val pages = jdbc.queryForObject(
                    "select variable_value + 0 from performance_schema.global_status where variable_name = 'Innodb_buffer_pool_pages_total'", Long::class.java,
                )!!
                if (pages in targetPages * 95 / 100..targetPages * 105 / 100) break
                Thread.sleep(200)
            }
        }
        println("MEASURE pool resized to ${gb}GB in $ms ms")
    }

    fun indexSizes() = jdbc.queryForList(
        "select index_name, stat_value * @@innodb_page_size div 1048576 mb from mysql.innodb_index_stats where database_name = database() and table_name = 'settlement_ledger_entry' and stat_name = 'size'",
    ).forEach { println("MEASURE index size ${it["index_name"]} ${it["mb"]} MB") }

    beforeSpec {
        jdbc.execute("create table digits (d int primary key)")
        jdbc.execute("insert into digits values (0),(1),(2),(3),(4),(5),(6),(7),(8),(9)")
        jdbc.execute(
            """
            insert into seller (id, name)
            select n + 1, concat('판매자', n + 1) from (select a.d * 1000 + b.d * 100 + c.d * 10 + e.d n from digits a, digits b, digits c, digits e) x
            """.trimIndent(),
        )
        jdbc.execute("insert into category (id, name, commission_rate_bp) values (1, '가전', 1000), (2, '식품', 1000), (3, '패션', 1000)")
        // 카테고리 조회는 정산에서 id·정산일만 읽는다. 금액 칸은 원장과 맞추지 않은 고정값이다
        jdbc.execute(
            """
            insert into settlement (id, seller_id, settlement_date, sale_amount, refund_amount, commission_amount, entry_count,
                                    carry_over_in, payout_amount, carry_over_out, payout_date, calculated_at, status)
            select t.n * 10000 + s.id, s.id, date_add('$firstDay', interval t.n day), 1000000, 0, 100000, 100, 0, 900000, 0,
                   date_add('$firstDay', interval t.n + 2 day), now(), 'PAID'
            from (select a.d * 10 + b.d n from digits a, digits b where a.d * 10 + b.d < $days) t, seller s
            order by t.n, s.id
            """.trimIndent(),
        )
        // 하루 100만 줄씩 4개를 함께 넣는다. id를 날짜 순서로 정해 두어 순서대로 쌓은 것과 같은 배치가 된다
        val (_, ms) = clock {
            Executors.newFixedThreadPool(4).use { pool ->
                pool.invokeAll(
                    (0 until days).map { day ->
                        Callable {
                            jdbc.execute(
                                """
                                insert into settlement_ledger_entry (id, event_id, order_id, order_item_id, seller_id, category_id, type, amount,
                                                                     commission_rate_bp, commission_amount, occurred_at, recorded_at, settleable_date, settlement_id)
                                select k, k, k, k, s, k % 3 + 1, if(r, 'REFUND', 'SALE'), if(r, -5000, 10000), 1000, if(r, -500, 1000),
                                       date_sub('$firstDay 10:00:00', interval ${2 - day} day), date_sub('$firstDay 10:00:01', interval ${2 - day} day),
                                       date_sub('$firstDay', interval ${1 - day} day), ${day * 10_000L} + s
                                from (
                                    select ${day * 1_000_000L} + n + 1 k, n % 10000 + 1 s, (n div 7) % 20 = 19 r
                                    from (select a.d * 100000 + b.d * 10000 + c.d * 1000 + e.d * 100 + f.d * 10 + g.d n
                                          from digits a, digits b, digits c, digits e, digits f, digits g) x
                                ) y
                                """.trimIndent(),
                            )
                        }
                    },
                ).forEach { it.get() }
            }
        }
        jdbc.execute("analyze table seller, settlement, settlement_ledger_entry")
        println("MEASURE seed: ledger ${jdbc.queryForObject("select count(*) from settlement_ledger_entry", Long::class.java)} rows in $ms ms")
        indexSizes()
    }

    // 판매자 조건을 원장에만 걸던 옛 쿼리와, 정산에도 거는 지금 쿼리(리포지토리)
    test("카테고리×월, 판매자 한 명: 판매자 조건을 원장에만 / 정산에도").config(timeout = 1.hours) {
        val ledgerOnly = category("$month and l.seller_id = 5000")
        val both = category("$month and l.seller_id = 5000 and s.seller_id = 5000")
        val condition = CategoryMonthlyCondition(december, sellerId = 5_000)
        val (first, firstMs) = clock { queries.findCategoryMonthly(condition) }
        println("MEASURE time ${LocalTime.now().withNano(0)} [월, 판매자 한 명, 정산에도, 첫 호출] $firstMs ms")
        first shouldBe rows(ledgerOnly)
        explain("월, 판매자 한 명, 정산에도", both)
        measure("월, 판매자 한 명, 정산에도(리포지토리)", reps = 5) { queries.findCategoryMonthly(condition) }
        // 앞서 부르지 않은 판매자 100명: 버퍼 풀에 없는 페이지를 읽는 비용
        val each = (1L..100L).map { clock { queries.findCategoryMonthly(CategoryMonthlyCondition(december, sellerId = it * 97)) }.second }.sorted()
        println("MEASURE time ${LocalTime.now().withNano(0)} [월, 서로 다른 판매자 100명 한 번씩] median ${each[50]} ms, p95 ${each[94]} ms, max ${each[99]} ms")
        measure("월, 판매자 한 명, 원장에만", reps = 1) { rows(ledgerOnly) }
    }

    test("카테고리×월: 지금 쿼리, 커버링 인덱스, 일 요약 테이블").config(timeout = 6.hours, enabled = monthScale != "seller") {
        val expected = queries.findCategoryMonthly(CategoryMonthlyCondition(december))
        println("MEASURE result $expected")
        rows(category(month)) shouldBe expected
        rows(category(month, wide)) shouldBe expected

        // 1. 지금 인덱스 그대로
        for (gb in listOf(3, 1)) {
            if (gb != 3) resizePool(gb)
            measure("월, 지금 쿼리(리포지토리)") { queries.findCategoryMonthly(CategoryMonthlyCondition(december)) }
            measure("월, 정산일 → 원장 인덱스 고정") { rows(category(month, wide)) }
            measure("하루 100만 줄") { rows(category(lastDay)) }
        }
        explain("월, 지금 쿼리, pool 1GB", category(month))
        explain("월, 정산일 → 원장 인덱스 고정, pool 1GB", category(month, wide))
        explain("하루, pool 1GB", category(lastDay))

        // 2. 일 요약: 하루치를 채우는 비용(정산 Job 뒤에 붙을 Step)과 월 조회
        jdbc.execute(
            """
            create table tmp_category_daily (settlement_date date not null, category_id bigint not null, entry_count bigint not null, sale_amount bigint not null,
                                             refund_amount bigint not null, commission_amount bigint not null, primary key (settlement_date, category_id))
            """.trimIndent(),
        )
        val fill = (0 until days).map { day ->
            clock {
                jdbc.update(
                    """
                    insert into tmp_category_daily
                    select /*+ JOIN_ORDER(s, l) INDEX(l $wide) */ s.settlement_date, l.category_id, count(*), sum(case when l.type = 'SALE' then l.amount else 0 end),
                           sum(case when l.type = 'REFUND' then l.amount else 0 end), sum(l.commission_amount)
                    from settlement s join settlement_ledger_entry l on l.settlement_id = s.id
                    where s.settlement_date = ? group by s.settlement_date, l.category_id
                    """.trimIndent(),
                    firstDay.plusDays(day.toLong()),
                )
            }.second
        }
        println("MEASURE time ${LocalTime.now().withNano(0)} [pool=1024MB 요약 하루치 채우기] median ${fill.sorted()[days / 2]} ms, all $fill")
        val summary =
            """
            select c.id, c.name, year(d.settlement_date) y, month(d.settlement_date) m, sum(d.entry_count), sum(d.sale_amount), sum(d.refund_amount), sum(d.commission_amount)
            from tmp_category_daily d join category c on c.id = d.category_id
            where d.settlement_date between '2026-12-01' and '2026-12-31'
            group by c.id, c.name, y, m order by y, m, c.id
            """.trimIndent()
        rows(summary) shouldBe expected
        measure("월, 일 요약 테이블", reps = 5) { rows(summary) }

        // 3. 커버링 인덱스(원장 본문을 안 읽는다)
        val (_, build) = clock {
            jdbc.execute("create index $covering on settlement_ledger_entry (settlement_id, category_id, type, amount, commission_amount)")
        }
        println("MEASURE covering index built in $build ms")
        jdbc.execute("analyze table settlement_ledger_entry")
        indexSizes()
        rows(category(month, covering)) shouldBe expected
        explain("월, 커버링 있음(옵티마이저 선택), pool 1GB", category(month))
        for (gb in listOf(1, 3)) {
            if (gb != 1) resizePool(gb)
            measure("월, 커버링 있음(리포지토리, 옵티마이저 선택)") { queries.findCategoryMonthly(CategoryMonthlyCondition(december)) }
            measure("월, 커버링 고정") { rows(category(month, covering)) }
        }
    }
})
