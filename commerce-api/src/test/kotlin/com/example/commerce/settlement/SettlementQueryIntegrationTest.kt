package com.example.commerce.settlement

import com.example.commerce.MySqlTestcontainersConfig
import com.example.commerce.product.domain.Category
import com.example.commerce.product.domain.CategoryRepository
import com.example.commerce.seller.domain.Seller
import com.example.commerce.seller.domain.SellerRepository
import com.example.commerce.settlement.domain.LedgerEntry
import com.example.commerce.settlement.domain.LedgerEntryRepository
import com.example.commerce.settlement.domain.Settlement
import com.example.commerce.settlement.domain.SettlementRepository
import com.example.commerce.settlement.domain.SettlementStatus
import com.example.commerce.settlement.query.CategoryMonthlyCondition
import com.example.commerce.settlement.query.CategoryMonthlySettlement
import com.example.commerce.settlement.query.SellerMonthAmounts
import com.example.commerce.settlement.query.SellerMonthlyCondition
import com.example.commerce.settlement.query.SettlementPeriod
import com.example.commerce.settlement.query.SettlementQueryRepository
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth

private fun date(y: Int, m: Int, d: Int): LocalDate = LocalDate.of(y, m, d)

/**
 * 월별 정산 집계 조회(QueryDSL)를 MySQL 위에서 본다. 정산은 Batch 없이 도메인으로 직접 만들어 저장한다(계산 규칙은 batch 테스트가 맡는다).
 *
 * 장면(판매자 A·B·C, 식품 10%·패션 13%)
 * - A 11/30 식품 10,000 / A 12/3 식품 20,000 + 패션 30,000 / A 식품 7,000은 아직 정산 전(조회에서 빠져야 한다)
 * - B 12/3 패션 50,000 / B 12/9 그 패션 40,000 반품(지급 0, 이월 34,800) / B 12/11 식품 60,000(받은 이월 34,800)
 * - C 12/15 식품 5,000(지급 완료 PAID) / C 2027-01-04 식품 1,000
 */
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop", "commerce.outbox.relay.enabled=false"])
@AutoConfigureMockMvc
@Import(MySqlTestcontainersConfig::class)
class SettlementQueryIntegrationTest(
    @Autowired private val queries: SettlementQueryRepository,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val tx: TransactionTemplate,
    @Autowired private val sellers: SellerRepository,
    @Autowired private val categories: CategoryRepository,
    @Autowired private val settlements: SettlementRepository,
    @Autowired private val ledger: LedgerEntryRepository,
) : FunSpec({
    var eventId = 900_000L
    var a = 0L
    var b = 0L
    var c = 0L
    var food = 0L
    var fashion = 0L
    val dec = SettlementPeriod(YearMonth.of(2026, 12), YearMonth.of(2026, 12))
    val novDec = SettlementPeriod(YearMonth.of(2026, 11), YearMonth.of(2026, 12))

    fun sale(sellerId: Long, categoryId: Long, rateBp: Int, amount: Long, confirmed: LocalDate): LedgerEntry {
        eventId++
        return LedgerEntry.sale(
            eventId = eventId, orderId = eventId, orderItemId = eventId, sellerId = sellerId, categoryId = categoryId,
            baseAmount = amount, commissionRateBp = rateBp,
            occurredAt = confirmed.minusDays(1).atTime(10, 0), recordedAt = confirmed.minusDays(1).atTime(10, 1),
        ).also { it.markSettleable(confirmed) }
    }

    fun refund(sale: LedgerEntry, amount: Long, on: LocalDate): LedgerEntry =
        LedgerEntry.refund(++eventId, sale, emptyList(), amount, on.atTime(10, 0), on.atTime(10, 1), on)

    /** 정산을 계산해 저장하고 원장을 묶는다(Batch Writer가 하는 일) */
    fun settle(sellerId: Long, on: LocalDate, entries: List<LedgerEntry>, carryOverIn: Long = 0): Settlement {
        val saved = settlements.save(Settlement.calculate(sellerId, on, entries, carryOverIn, on.plusDays(2), on.atTime(0, 30)))
        entries.forEach {
            it.assignSettlement(saved.id!!)
            ledger.save(it)
        }
        return saved
    }

    beforeSpec {
        tx.executeWithoutResult {
            a = sellers.save(Seller("판매자A")).id!!
            b = sellers.save(Seller("판매자B")).id!!
            c = sellers.save(Seller("판매자C")).id!!
            food = categories.save(Category("식품", 1_000)).id!!
            fashion = categories.save(Category("패션", 1_300)).id!!

            settle(a, date(2026, 11, 30), listOf(sale(a, food, 1_000, 10_000, date(2026, 11, 29))))
            settle(a, date(2026, 12, 3), listOf(sale(a, food, 1_000, 20_000, date(2026, 12, 2)), sale(a, fashion, 1_300, 30_000, date(2026, 12, 2))))
            ledger.save(sale(a, food, 1_000, 7_000, date(2026, 12, 20)))

            val bFashion = sale(b, fashion, 1_300, 50_000, date(2026, 12, 2))
            settle(b, date(2026, 12, 3), listOf(bFashion))
            settle(b, date(2026, 12, 9), listOf(refund(bFashion, 40_000, date(2026, 12, 8)))).carryOverOut shouldBe 34_800
            settle(b, date(2026, 12, 11), listOf(sale(b, food, 1_000, 60_000, date(2026, 12, 10))), carryOverIn = 34_800).payoutAmount shouldBe 19_200

            settle(c, date(2026, 12, 15), listOf(sale(c, food, 1_000, 5_000, date(2026, 12, 14)))).markPaid(LocalDateTime.of(2026, 12, 17, 0, 30))
            settle(c, date(2027, 1, 4), listOf(sale(c, food, 1_000, 1_000, date(2027, 1, 3))))
        }
    }

    test("판매자×월: 판매자 2명씩 키셋 페이지, 달마다 정산 합계") {
        val first = queries.findSellerMonthly(SellerMonthlyCondition(novDec, size = 2))
        first.sellers.map { it.sellerId } shouldBe listOf(a, b)
        first.nextCursor shouldBe b
        first.sellers[0].months.map { it.month to it.payoutAmount } shouldBe listOf(
            YearMonth.of(2026, 11) to 9_000L,
            YearMonth.of(2026, 12) to 20_000L - 2_000 + 30_000 - 3_900,
        )
        // B 12월: 정산 3건(판매 → 반품으로 이월 → 이월을 빼고 지급)
        first.sellers[1].months.single() shouldBe SellerMonthAmounts(
            month = YearMonth.of(2026, 12),
            settlementCount = 3,
            saleAmount = 110_000,
            refundAmount = -40_000,
            commissionAmount = 6_500 - 5_200 + 6_000,
            carryOverIn = 34_800,
            payoutAmount = 43_500 + 0 + 19_200,
            carryOverOut = 34_800,
        )
        first.sellers.flatMap { it.months }.forEach {
            (it.saleAmount + it.refundAmount - it.commissionAmount - it.carryOverIn) shouldBe (it.payoutAmount - it.carryOverOut)
        }

        val second = queries.findSellerMonthly(SellerMonthlyCondition(novDec, afterSellerId = first.nextCursor, size = 2))
        second.sellers.map { it.sellerId to it.months.map { m -> m.month } } shouldBe listOf(c to listOf(YearMonth.of(2026, 12)))
        second.nextCursor shouldBe null
    }

    test("판매자×월 동적 조건: 판매자·지급 상태·기간") {
        queries.findSellerMonthly(SellerMonthlyCondition(novDec, sellerId = a)).sellers.map { it.sellerId } shouldBe listOf(a)
        queries.findSellerMonthly(SellerMonthlyCondition(novDec, status = SettlementStatus.PAID)).sellers.map { it.sellerId } shouldBe listOf(c)
        val jan = SettlementPeriod(YearMonth.of(2027, 1), YearMonth.of(2027, 1))
        queries.findSellerMonthly(SellerMonthlyCondition(jan)).sellers.single().months.single().saleAmount shouldBe 1_000
        queries.findSellerMonthly(SellerMonthlyCondition(novDec, afterSellerId = c)).sellers.shouldBeEmpty()
    }

    test("카테고리×월: 정산에 묶인 원장만, 판매·환불을 나눠 합친다") {
        queries.findCategoryMonthly(CategoryMonthlyCondition(novDec)) shouldBe listOf(
            CategoryMonthlySettlement(food, "식품", YearMonth.of(2026, 11), 1, 10_000, 0, 1_000),
            // A 20,000 + B 60,000 + C 5,000. A의 7,000은 아직 정산 전이라 빠진다
            CategoryMonthlySettlement(food, "식품", YearMonth.of(2026, 12), 3, 85_000, 0, 2_000 + 6_000 + 500),
            CategoryMonthlySettlement(fashion, "패션", YearMonth.of(2026, 12), 3, 80_000, -40_000, 3_900 + 6_500 - 5_200),
        )
        queries.findCategoryMonthly(CategoryMonthlyCondition(dec, sellerId = b, categoryId = fashion)) shouldBe listOf(
            CategoryMonthlySettlement(fashion, "패션", YearMonth.of(2026, 12), 2, 50_000, -40_000, 1_300),
        )
        // 판매자만: 다른 판매자의 원장과 A의 정산 전 7,000이 빠진다
        queries.findCategoryMonthly(CategoryMonthlyCondition(dec, sellerId = a)) shouldBe listOf(
            CategoryMonthlySettlement(food, "식품", YearMonth.of(2026, 12), 1, 20_000, 0, 2_000),
            CategoryMonthlySettlement(fashion, "패션", YearMonth.of(2026, 12), 1, 30_000, 0, 3_900),
        )
    }

    test("두 조회의 판매·환불·수수료 합이 달마다 같다") {
        val period = SettlementPeriod(YearMonth.of(2026, 11), YearMonth.of(2027, 1))
        val bySeller = generateSequence(queries.findSellerMonthly(SellerMonthlyCondition(period, size = 1))) { page ->
            page.nextCursor?.let { queries.findSellerMonthly(SellerMonthlyCondition(period, afterSellerId = it, size = 1)) }
        }.flatMap { it.sellers }.flatMap { it.months }
            .groupBy({ it.month }, { listOf(it.saleAmount, it.refundAmount, it.commissionAmount) })
        val byCategory = queries.findCategoryMonthly(CategoryMonthlyCondition(period))
            .groupBy({ it.month }, { listOf(it.saleAmount, it.refundAmount, it.commissionAmount) })

        fun Map<YearMonth, List<List<Long>>>.summed() = mapValues { (_, rows) -> rows.reduce { x, y -> x.zip(y, Long::plus) } }
        bySeller.summed() shouldBe byCategory.summed()
        bySeller.keys shouldBe setOf(YearMonth.of(2026, 11), YearMonth.of(2026, 12), YearMonth.of(2027, 1))
    }

    test("HTTP: yyyy-MM 기간, 응답의 월은 문자열, 잘못된 기간·크기는 400") {
        mockMvc.get("/admin/settlements/sellers/monthly?from=2026-11&to=2026-12&size=2").andExpect {
            status { isOk() }
            jsonPath("$.sellers[0].sellerName") { value("판매자A") }
            jsonPath("$.sellers[0].months[1].month") { value("2026-12") }
            jsonPath("$.nextCursor") { value(b) }
        }
        mockMvc.get("/admin/settlements/categories/monthly?from=2026-12&to=2026-12&categoryId=$fashion").andExpect {
            status { isOk() }
            jsonPath("$[0].categoryName") { value("패션") }
            jsonPath("$[0].refundAmount") { value(-40_000) }
        }
        listOf(
            "/admin/settlements/sellers/monthly?from=2026-12&to=2026-11",
            "/admin/settlements/sellers/monthly?from=2026-01&to=2027-01",
            "/admin/settlements/sellers/monthly?from=2026-12&to=2026-12&size=0",
            "/admin/settlements/categories/monthly?from=2026-12&to=2026-11",
        ).forEach { path ->
            mockMvc.get(path).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("INVALID_REQUEST") }
            }
        }
        mockMvc.get("/admin/settlements/sellers/monthly?from=2026-12").andExpect { status { isBadRequest() } }
    }
})
