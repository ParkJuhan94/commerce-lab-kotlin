package com.example.commerce.settlement.measure

import com.example.commerce.MySqlTestcontainersConfig
import com.example.commerce.settlement.query.CategoryMonthlyCondition
import com.example.commerce.settlement.query.SellerMonthlyCondition
import com.example.commerce.settlement.query.SettlementPeriod
import com.example.commerce.settlement.query.SettlementQueryRepository
import io.kotest.core.annotation.Condition
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.Spec
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import java.time.YearMonth
import kotlin.reflect.KClass

/** `-Pmeasure`일 때만 돈다(labs의 MeasureEnabled와 같은 시스템 속성) */
class MeasureEnabled : Condition {
    override fun evaluate(kclass: KClass<out Spec>): Boolean = System.getProperty("coupon.measure") == "true"
}

/**
 * 월별 정산 집계 조회의 실행 계획. 판매자 1만 명 × 61일(2026-11-01 ~ 12-31) 정산 61만 건, 정산마다 원장 1줄.
 *
 * 비교: 판매자 단위 2단계(1단계 판매자 id 키셋 + 2단계 그 판매자들 GROUP BY)와, 버린 안인 함수 GROUP BY 한 쿼리 키셋.
 * 앞 페이지(커서 0)와 깊은 페이지(커서 9,980)를 EXPLAIN ANALYZE로 보고, 리포지토리 메서드를 직접 불러 걸린 시간을 잰다.
 */
@EnabledIf(MeasureEnabled::class)
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop", "commerce.outbox.relay.enabled=false", "spring.jpa.show-sql=true"])
@Import(MySqlTestcontainersConfig::class)
class SettlementQueryExplainMeasurement(
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val queries: SettlementQueryRepository,
) : FunSpec({
    val sellers = 10_000
    val dec = SettlementPeriod(YearMonth.of(2026, 12), YearMonth.of(2026, 12))

    beforeSpec {
        val started = System.nanoTime()
        jdbc.execute(
            ConnectionCallback { con ->
                con.createStatement().use { st ->
                    // 임시 테이블은 한 쿼리에서 두 번 못 연다(1137 Can't reopen table) → 일반 테이블
                    st.execute("create table digits (d int primary key)")
                    st.execute("insert into digits values (0),(1),(2),(3),(4),(5),(6),(7),(8),(9)")
                    st.execute(
                        """
                        insert into seller (id, name)
                        select a.d * 1000 + b.d * 100 + c.d * 10 + e.d + 1, concat('판매자', a.d * 1000 + b.d * 100 + c.d * 10 + e.d + 1)
                        from digits a, digits b, digits c, digits e
                        """.trimIndent(),
                    )
                    st.execute("insert into category (id, name, commission_rate_bp) values (1, '가전', 700), (2, '식품', 1000), (3, '패션', 1300)")
                    st.execute(
                        """
                        insert into settlement (seller_id, settlement_date, sale_amount, refund_amount, commission_amount, entry_count,
                                                carry_over_in, payout_amount, carry_over_out, payout_date, calculated_at, status)
                        select s.id, date_add('2026-11-01', interval t.n day), 10000, 0, 1000, 1, 0, 9000, 0,
                               date_add('2026-11-03', interval t.n day), now(), 'PAID'
                        from seller s,
                             (select a.d * 10 + b.d n from digits a, digits b where a.d * 10 + b.d < 61) t
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        insert into settlement_ledger_entry (event_id, order_id, order_item_id, seller_id, category_id, type, amount,
                                                             commission_rate_bp, commission_amount, occurred_at, recorded_at, settleable_date, settlement_id)
                        select id, id, id, seller_id, seller_id % 3 + 1, 'SALE', 10000, 1000, 1000, calculated_at, calculated_at,
                               date_sub(settlement_date, interval 1 day), id
                        from settlement
                        """.trimIndent(),
                    )
                    st.execute("drop table digits")
                    st.execute("analyze table seller, settlement, settlement_ledger_entry")
                }
            },
        )
        val count = jdbc.queryForObject("select count(*) from settlement", Long::class.java)
        println("MEASURE seed: settlement $count rows in ${(System.nanoTime() - started) / 1_000_000} ms")
    }

    fun explain(label: String, sql: String) {
        val plan = jdbc.queryForList("explain analyze $sql", String::class.java).joinToString("\n")
        println("MEASURE explain [$label]\n$plan\n")
    }

    test("실행 계획: 1단계 판매자 키셋, 2단계 GROUP BY, 버린 안(함수 GROUP BY 키셋), 카테고리") {
        val range = "s.settlement_date between '2026-12-01' and '2026-12-31'"
        for (cursor in listOf(0, 9_980)) {
            explain(
                "1단계 cursor=$cursor",
                "select distinct s.seller_id from settlement s where $range and s.seller_id > $cursor order by s.seller_id limit 21",
            )
            explain(
                "버린 안 한 쿼리 cursor=$cursor",
                """
                select s.seller_id, sl.name, year(s.settlement_date), month(s.settlement_date), count(s.id), sum(s.sale_amount), sum(s.payout_amount)
                from settlement s join seller sl on sl.id = s.seller_id
                where $range and s.seller_id > $cursor
                group by s.seller_id, sl.name, year(s.settlement_date), month(s.settlement_date)
                order by s.seller_id, year(s.settlement_date), month(s.settlement_date) limit 21
                """.trimIndent(),
            )
        }
        val ids = (9_981..10_000).joinToString(",")
        explain(
            "2단계 판매자 20명",
            """
            select s.seller_id, sl.name, year(s.settlement_date), month(s.settlement_date), count(s.id), sum(s.sale_amount), sum(s.payout_amount)
            from settlement s join seller sl on sl.id = s.seller_id
            where $range and s.seller_id in ($ids)
            group by s.seller_id, sl.name, year(s.settlement_date), month(s.settlement_date)
            order by s.seller_id, year(s.settlement_date), month(s.settlement_date)
            """.trimIndent(),
        )
        explain(
            "카테고리×월 12월",
            """
            select c.id, c.name, year(s.settlement_date), month(s.settlement_date), count(l.id), sum(l.amount), sum(l.commission_amount)
            from settlement_ledger_entry l join settlement s on s.id = l.settlement_id join category c on c.id = l.category_id
            where $range
            group by c.id, c.name, year(s.settlement_date), month(s.settlement_date)
            """.trimIndent(),
        )
    }

    test("리포지토리 메서드 걸린 시간(워밍업 2회 뒤 5회 중앙값)") {
        fun median(label: String, block: () -> Unit) {
            repeat(2) { block() }
            val ms = (1..5).map {
                val t = System.nanoTime()
                block()
                (System.nanoTime() - t) / 1_000_000.0
            }.sorted()
            println("MEASURE time [$label] median ${"%.1f".format(ms[2])} ms, all $ms")
        }
        median("판매자 페이지 cursor=0") { queries.findSellerMonthly(SellerMonthlyCondition(dec)) }
        median("판매자 페이지 cursor=9980") { queries.findSellerMonthly(SellerMonthlyCondition(dec, afterSellerId = 9_980)) }
        median("버린 안 한 쿼리 cursor=0") {
            jdbc.queryForList(
                """
                select s.seller_id, sl.name, year(s.settlement_date), month(s.settlement_date), count(s.id), sum(s.sale_amount), sum(s.payout_amount)
                from settlement s join seller sl on sl.id = s.seller_id
                where s.settlement_date between '2026-12-01' and '2026-12-31' and s.seller_id > 0
                group by s.seller_id, sl.name, year(s.settlement_date), month(s.settlement_date)
                order by s.seller_id, year(s.settlement_date), month(s.settlement_date) limit 21
                """.trimIndent(),
            )
        }
        median("카테고리×월 12월") { queries.findCategoryMonthly(CategoryMonthlyCondition(dec)) }
    }

    // 마지막에 돈다(인덱스를 지운다). 시드가 두 달뿐이라 12월이 절반 → 좁은 기간(하루 = 1/61)에서 원장의 settlement_id 인덱스를 쓰는지 본다(PR5에서 idx_ledger_settlement → idx_ledger_settlement_seller의 앞 칸)
    test("카테고리 조회와 원장 settlement_id 인덱스: 기간 폭 × 인덱스 있음/없음") {
        fun category(range: String) =
            """
            select c.id, c.name, year(s.settlement_date), month(s.settlement_date), count(l.id), sum(l.amount), sum(l.commission_amount)
            from settlement_ledger_entry l join settlement s on s.id = l.settlement_id join category c on c.id = l.category_id
            where $range
            group by c.id, c.name, year(s.settlement_date), month(s.settlement_date)
            """.trimIndent()
        val oneDay = "s.settlement_date between '2026-12-31' and '2026-12-31'"
        fun timed(label: String, sql: String) {
            repeat(2) { jdbc.queryForList(sql) }
            val ms = (1..5).map {
                val t = System.nanoTime()
                jdbc.queryForList(sql)
                (System.nanoTime() - t) / 1_000_000.0
            }.sorted()
            println("MEASURE time [$label] median ${"%.1f".format(ms[2])} ms")
        }
        explain("카테고리 하루, 인덱스 있음", category(oneDay))
        timed("카테고리 하루, 인덱스 있음", category(oneDay))
        // PR4의 좁은 인덱스 (settlement_id)와 같은 데이터에서 번갈아 잰다: 하루 조회가 24.8 → 49.2ms로 나온 것이 인덱스 폭 때문인지
        jdbc.execute("create index idx_tmp_ledger_settlement on settlement_ledger_entry (settlement_id)")
        fun pinned(index: String) = category(oneDay).replaceFirst("select", "select /*+ JOIN_ORDER(s, l) INDEX(l $index) */")
        repeat(4) { round ->
            timed("카테고리 하루, 좁은 인덱스 ${round + 1}회차", pinned("idx_tmp_ledger_settlement"))
            timed("카테고리 하루, 넓은 인덱스 ${round + 1}회차", pinned("idx_ledger_settlement_seller"))
        }
        jdbc.execute("alter table settlement_ledger_entry drop index idx_tmp_ledger_settlement")
        jdbc.execute("alter table settlement_ledger_entry drop index idx_ledger_settlement_seller")
        explain("카테고리 하루, 인덱스 없음", category(oneDay))
        timed("카테고리 하루, 인덱스 없음", category(oneDay))
        explain("카테고리 12월, 인덱스 없음", category("s.settlement_date between '2026-12-01' and '2026-12-31'"))
    }
})
