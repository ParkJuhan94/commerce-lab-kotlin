package com.example.commerce.settlement.api

import com.example.commerce.settlement.domain.SettlementStatus
import com.example.commerce.settlement.query.CategoryMonthlyCondition
import com.example.commerce.settlement.query.CategoryMonthlySettlement
import com.example.commerce.settlement.query.SellerMonthlyCondition
import com.example.commerce.settlement.query.SellerMonthlyPage
import com.example.commerce.settlement.query.SettlementPeriod
import com.example.commerce.settlement.query.SettlementQueryRepository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.YearMonth

/**
 * 관리자 월별 정산 집계 조회. 월은 정산일 기준, 기간은 `from`·`to`(yyyy-MM, 양 끝 포함, 최대 12개월).
 * 인증이 없는 실습이라 관리자 확인은 하지 않는다. 실제 서비스라면 관리자 권한을 확인한다.
 */
@RestController
@RequestMapping("/admin/settlements")
class SettlementQueryController(private val queries: SettlementQueryRepository) {
    /** 판매자×월. 판매자 [size]명 단위 키셋 페이지, 다음 페이지는 응답의 `nextCursor`를 [cursor]로 넘긴다 */
    @GetMapping("/sellers/monthly")
    fun sellerMonthly(
        @RequestParam from: YearMonth,
        @RequestParam to: YearMonth,
        @RequestParam(required = false) sellerId: Long?,
        @RequestParam(required = false) status: SettlementStatus?,
        @RequestParam(required = false) cursor: Long?,
        @RequestParam(defaultValue = "${SellerMonthlyCondition.DEFAULT_SIZE}") size: Int,
    ): SellerMonthlyPage = queries.findSellerMonthly(
        SellerMonthlyCondition(SettlementPeriod(from, to), sellerId, status, cursor, size),
    )

    /** 카테고리×월. 정산에 묶인 원장만 센다 */
    @GetMapping("/categories/monthly")
    fun categoryMonthly(
        @RequestParam from: YearMonth,
        @RequestParam to: YearMonth,
        @RequestParam(required = false) sellerId: Long?,
        @RequestParam(required = false) categoryId: Long?,
    ): List<CategoryMonthlySettlement> = queries.findCategoryMonthly(
        CategoryMonthlyCondition(SettlementPeriod(from, to), sellerId, categoryId),
    )
}
