package com.example.commerce.settlement.query

import com.example.commerce.product.domain.QCategory
import com.example.commerce.seller.domain.QSeller
import com.example.commerce.settlement.domain.LedgerEntryType
import com.example.commerce.settlement.domain.QLedgerEntry
import com.example.commerce.settlement.domain.QSettlement
import com.querydsl.core.types.Projections
import com.querydsl.core.types.dsl.CaseBuilder
import com.querydsl.jpa.impl.JPAQueryFactory
import jakarta.persistence.EntityManager
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.time.YearMonth

@Configuration(proxyBeanMethods = false)
class QuerydslConfig {
    @Bean
    fun jpaQueryFactory(entityManager: EntityManager): JPAQueryFactory = JPAQueryFactory(entityManager)
}

/**
 * 관리자 월별 정산 집계(QueryDSL, OpenFeign 포크 7.x). 쓰기는 JPA 엔티티·Batch가 하고 여기는 읽기만 한다.
 * 정산·원장은 판매자·카테고리와 연관 매핑 없이 ID만 갖고 있어서(맥락끼리 ID로만 잇는다) 조인은 `join(엔티티).on(id 비교)`로 쓴다.
 */
@Repository
@Transactional(readOnly = true)
class SettlementQueryRepository(private val query: JPAQueryFactory) {
    private val s = QSettlement.settlement
    private val seller = QSeller.seller
    private val ledger = QLedgerEntry.ledgerEntry
    private val category = QCategory.category

    /**
     * 판매자×월 집계를 판매자 단위 키셋 페이지로 읽는다(사용자 선택: 판매자 단위 2단계).
     *
     * 1. 기간 안에 정산이 있는 판매자 id를 `seller_id > 커서` 순서로 size + 1명 고른다. 유니크 인덱스 `(seller_id, settlement_date)`를
     *    순서대로 읽다가 LIMIT에서 멈출 수 있어 깊은 페이지도 비용이 일정하다
     * 2. 고른 판매자만 월별로 GROUP BY 한다
     *
     * 월을 `YEAR()`·`MONTH()`로 묶는 한 쿼리에 키셋을 걸면 함수 그룹이라 인덱스 순서로 끊지 못하고, 커서 뒤 행을 전부 집계한 뒤 자른다.
     */
    fun findSellerMonthly(condition: SellerMonthlyCondition): SellerMonthlyPage {
        val filters = arrayOf(
            s.settlementDate.between(condition.period.firstDay, condition.period.lastDay),
            condition.sellerId?.let { s.sellerId.eq(it) },
            condition.status?.let { s.status.eq(it) },
        )
        val candidates = query
            .select(s.sellerId).distinct()
            .from(s)
            .where(*filters, condition.afterSellerId?.let { s.sellerId.gt(it) })
            .orderBy(s.sellerId.asc())
            .limit(condition.size + 1L)
            .fetch()
        val pageIds = candidates.take(condition.size)
        if (pageIds.isEmpty()) return SellerMonthlyPage(emptyList(), null)

        val year = s.settlementDate.year()
        val month = s.settlementDate.month()
        val rows = query
            .select(
                Projections.constructor(
                    SellerMonthRow::class.java,
                    s.sellerId, seller.name, year, month, s.count(),
                    s.saleAmount.sumLong(), s.refundAmount.sumLong(), s.commissionAmount.sumLong(),
                    s.carryOverIn.sumLong(), s.payoutAmount.sumLong(), s.carryOverOut.sumLong(),
                ),
            )
            .from(s)
            .join(seller).on(seller.id.eq(s.sellerId))
            .where(*filters, s.sellerId.`in`(pageIds))
            .groupBy(s.sellerId, seller.name, year, month)
            .orderBy(s.sellerId.asc(), year.asc(), month.asc())
            .fetch()

        val sellers = rows.groupBy { it.sellerId }.map { (sellerId, months) ->
            SellerMonthlySettlement(sellerId, months.first().sellerName, months.map { it.toAmounts() })
        }
        return SellerMonthlyPage(sellers, if (candidates.size > condition.size) pageIds.last() else null)
    }

    /**
     * 카테고리×월 집계. 원장 → 묶인 정산(정산일로 기간) → 카테고리를 조인한다. 아직 정산에 묶이지 않은 원장은 빠진다.
     * 판매·환불은 원장 종류로 나눈다(판매 +, 환불 −).
     *
     * 판매자 조건은 정산과 원장 양쪽에 건다. 원장에만 걸면 정산을 `(seller_id, settlement_date)`로 좁히지 못해 원장을 전부 읽는다
     * (3,100만 줄에서 판매자 한 명에 47초). 정산은 자기 판매자의 원장만 묶으므로 결과는 같다.
     */
    fun findCategoryMonthly(condition: CategoryMonthlyCondition): List<CategoryMonthlySettlement> {
        val year = s.settlementDate.year()
        val month = s.settlementDate.month()
        return query
            .select(
                Projections.constructor(
                    CategoryMonthRow::class.java,
                    category.id, category.name, year, month, ledger.count(),
                    amountOf(LedgerEntryType.SALE), amountOf(LedgerEntryType.REFUND), ledger.commissionAmount.sumLong(),
                ),
            )
            .from(ledger)
            .join(s).on(s.id.eq(ledger.settlementId))
            .join(category).on(category.id.eq(ledger.categoryId))
            .where(
                s.settlementDate.between(condition.period.firstDay, condition.period.lastDay),
                condition.sellerId?.let { s.sellerId.eq(it).and(ledger.sellerId.eq(it)) },
                condition.categoryId?.let { ledger.categoryId.eq(it) },
            )
            .groupBy(category.id, category.name, year, month)
            .orderBy(year.asc(), month.asc(), category.id.asc())
            .fetch()
            .map { it.toResult() }
    }

    private fun amountOf(type: LedgerEntryType) =
        CaseBuilder().`when`(ledger.type.eq(type)).then(ledger.amount).otherwise(0L).sumLong()
}

/** QueryDSL 생성자 프로젝션용. SUM은 Long, YEAR·MONTH는 Integer로 온다 */
internal data class SellerMonthRow(
    val sellerId: Long,
    val sellerName: String,
    val year: Int,
    val month: Int,
    val settlementCount: Long,
    val saleAmount: Long,
    val refundAmount: Long,
    val commissionAmount: Long,
    val carryOverIn: Long,
    val payoutAmount: Long,
    val carryOverOut: Long,
) {
    fun toAmounts() = SellerMonthAmounts(
        month = YearMonth.of(year, month),
        settlementCount = settlementCount,
        saleAmount = saleAmount,
        refundAmount = refundAmount,
        commissionAmount = commissionAmount,
        carryOverIn = carryOverIn,
        payoutAmount = payoutAmount,
        carryOverOut = carryOverOut,
    )
}

internal data class CategoryMonthRow(
    val categoryId: Long,
    val categoryName: String,
    val year: Int,
    val month: Int,
    val entryCount: Long,
    val saleAmount: Long,
    val refundAmount: Long,
    val commissionAmount: Long,
) {
    fun toResult() = CategoryMonthlySettlement(categoryId, categoryName, YearMonth.of(year, month), entryCount, saleAmount, refundAmount, commissionAmount)
}
