package com.example.commerce.settlement.query

import com.example.commerce.common.CommerceError
import com.example.commerce.common.CommerceException
import com.example.commerce.settlement.domain.SettlementStatus
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/**
 * 조회 기간(월 단위, 양 끝 포함). 월은 정산일(`settlement_date`) 기준이다(사용자 선택): 원장 조회도 묶인 정산의 정산일을 따라가서
 * 판매자 조회와 카테고리 조회가 같은 달로 맞는다. 결제·입금한 달과는 다를 수 있다.
 */
data class SettlementPeriod(val from: YearMonth, val to: YearMonth) {
    init {
        if (from.isAfter(to)) invalid("시작 월이 끝 월보다 늦다: $from ~ $to")
        if (ChronoUnit.MONTHS.between(from, to) >= MAX_MONTHS) invalid("조회 기간은 최대 ${MAX_MONTHS}개월이다: $from ~ $to")
    }

    val firstDay: LocalDate get() = from.atDay(1)
    val lastDay: LocalDate get() = to.atEndOfMonth()

    companion object {
        const val MAX_MONTHS = 12
    }
}

/** 판매자×월 조회. [afterSellerId]는 키셋 커서(앞 페이지 응답의 nextCursor) */
data class SellerMonthlyCondition(
    val period: SettlementPeriod,
    val sellerId: Long? = null,
    val status: SettlementStatus? = null,
    val afterSellerId: Long? = null,
    val size: Int = DEFAULT_SIZE,
) {
    init {
        if (size !in 1..MAX_SIZE) invalid("페이지 크기는 1~$MAX_SIZE 이다: $size")
    }

    companion object {
        const val DEFAULT_SIZE = 20
        const val MAX_SIZE = 100
    }
}

/** 카테고리×월 조회. 카테고리 수가 적어 페이지를 나누지 않는다 */
data class CategoryMonthlyCondition(
    val period: SettlementPeriod,
    val sellerId: Long? = null,
    val categoryId: Long? = null,
)

/** 판매자 [size]명 단위 페이지. 다음 판매자가 있으면 [nextCursor]에 이 페이지 마지막 판매자 id */
data class SellerMonthlyPage(val sellers: List<SellerMonthlySettlement>, val nextCursor: Long?)

data class SellerMonthlySettlement(val sellerId: Long, val sellerName: String, val months: List<SellerMonthAmounts>)

/** 그 달 정산들의 합계. 판매 + 환불 − 수수료 − 받은 이월 = 지급 − 넘길 이월(정산 한 건마다 성립하므로 합에도 성립) */
data class SellerMonthAmounts(
    val month: YearMonth,
    val settlementCount: Long,
    val saleAmount: Long,
    val refundAmount: Long,
    val commissionAmount: Long,
    val carryOverIn: Long,
    val payoutAmount: Long,
    val carryOverOut: Long,
)

/**
 * 그 달 정산에 묶인 원장의 카테고리별 합계. 지급·이월은 정산 단위 값이라 카테고리로 나눌 수 없어 없다.
 * 같은 기간·판매자 조건이면 판매·환불·수수료 합이 판매자×월 조회와 같다.
 */
data class CategoryMonthlySettlement(
    val categoryId: Long,
    val categoryName: String,
    val month: YearMonth,
    val entryCount: Long,
    val saleAmount: Long,
    val refundAmount: Long,
    val commissionAmount: Long,
)

private fun invalid(message: String): Nothing = throw CommerceException(CommerceError.INVALID_REQUEST, message)
