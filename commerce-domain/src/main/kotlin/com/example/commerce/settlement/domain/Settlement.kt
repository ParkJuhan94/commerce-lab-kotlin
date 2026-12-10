package com.example.commerce.settlement.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 판매자 × 정산일 정산 요약. 루트는 합계만 갖고, 원장 항목은 `settlement_id`로 이 정산을 가리킨다(한 판매자의 하루 건수가 많아도 루트가 커지지 않는다).
 * 대가로 "정산 합계 = 묶인 원장 합계"는 이 애그리거트 안에서 지킬 수 없어 정산 Job의 대사 Step이 검증한다.
 *
 * 금액 흐름: 원장 판매자 몫([ledgerSellerAmount]) − 받은 이월([carryOverIn]) = 지급액([payoutAmount]) − 넘길 이월([carryOverOut]).
 * 둘 중 하나만 0보다 크다(지급하거나 이월하거나).
 *
 * 지키는 불변식
 * - 지급액 ≥ 0. 모자라면 지급 0원, 모자란 만큼 다음 정산으로 이월([SellerCarryOver])
 * - `(seller_id, settlement_date)` 유니크: 같은 판매자의 같은 날 정산은 하나(Job을 다시 돌려도 중복 0건)
 * - `PAID` 이후 바뀌지 않는다. 그 뒤 환불은 환불한 날의 정산에서 상계한다
 */
@Entity
@Table(
    name = "settlement",
    uniqueConstraints = [UniqueConstraint(name = "uk_settlement_seller_date", columnNames = ["seller_id", "settlement_date"])],
    indexes = [
        Index(name = "idx_settlement_date", columnList = "settlement_date"),
        // 지급 Job: 입금 예정일이 된 CALCULATED 정산
        Index(name = "idx_settlement_payout", columnList = "status, payout_date"),
    ],
)
class Settlement private constructor(
    @Column(name = "seller_id", nullable = false)
    val sellerId: Long,

    /** 이 날짜의 Job이 정산 가능일 ≤ 전날인 원장을 묶었다 */
    @Column(name = "settlement_date", nullable = false)
    val settlementDate: LocalDate,

    /** 판매 원장 금액 합(≥ 0) */
    @Column(name = "sale_amount", nullable = false)
    val saleAmount: Long,

    /** 환불 원장 금액 합(≤ 0) */
    @Column(name = "refund_amount", nullable = false)
    val refundAmount: Long,

    /** 원장 수수료 합(판매 수수료 − 환급 수수료). 환불만 있는 날은 음수 */
    @Column(name = "commission_amount", nullable = false)
    val commissionAmount: Long,

    @Column(name = "entry_count", nullable = false)
    val entryCount: Int,

    /** 앞 정산에서 넘어와 이번에 뺀 이월금(≥ 0) */
    @Column(name = "carry_over_in", nullable = false)
    val carryOverIn: Long,

    @Column(name = "payout_amount", nullable = false)
    val payoutAmount: Long,

    /** 이번에 다 못 빼서 다음 정산으로 넘기는 금액(≥ 0) */
    @Column(name = "carry_over_out", nullable = false)
    val carryOverOut: Long,

    /** 입금 예정일 = 정산일 + N영업일 */
    @Column(name = "payout_date", nullable = false)
    val payoutDate: LocalDate,

    @Column(name = "calculated_at", nullable = false)
    val calculatedAt: LocalDateTime,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    var status: SettlementStatus = SettlementStatus.CALCULATED
        protected set

    @Column(name = "paid_at")
    var paidAt: LocalDateTime? = null
        protected set

    init {
        check(saleAmount >= 0 && refundAmount <= 0) { "판매 합은 0 이상, 환불 합은 0 이하여야 한다: $saleAmount, $refundAmount" }
        check(entryCount > 0) { "원장 항목 없는 정산이다: 판매자 $sellerId, $settlementDate" }
        check(carryOverIn >= 0 && carryOverOut >= 0) { "이월금은 0 이상이어야 한다: $carryOverIn, $carryOverOut" }
        check(payoutAmount >= 0) { "지급액은 0 이상이어야 한다: $payoutAmount" }
        check(payoutAmount == 0L || carryOverOut == 0L) { "지급하면서 이월할 수 없다: $payoutAmount, $carryOverOut" }
        check(payoutAmount - carryOverOut == ledgerSellerAmount - carryOverIn) {
            "지급액 − 넘길 이월 ≠ 원장 판매자 몫 − 받은 이월: $payoutAmount − $carryOverOut, $ledgerSellerAmount − $carryOverIn"
        }
        check(payoutDate.isAfter(settlementDate)) { "입금 예정일은 정산일 뒤여야 한다: $settlementDate → $payoutDate" }
    }

    /** 묶인 원장의 판매자 몫 합(판매 + 환불 − 수수료) */
    val ledgerSellerAmount: Long get() = saleAmount + refundAmount - commissionAmount

    /** 모의 지급. CALCULATED에서 한 번만, PAID 뒤에는 아무것도 바뀌지 않는다 */
    fun markPaid(now: LocalDateTime) {
        check(status == SettlementStatus.CALCULATED) { "지급할 수 없는 정산이다: $id $status" }
        status = SettlementStatus.PAID
        paidAt = now
    }

    companion object {
        /**
         * 판매자 [sellerId]의 [settlementDate] 정산을 계산한다. [entries]는 정산 가능일 ≤ 정산일 전날이면서 아직 어느 정산에도 묶이지 않은
         * 그 판매자의 원장, [carryOverIn]은 아직 소멸하지 않은 이월금 합이다. 묶는 표시(`assignSettlement`)와 이월 소멸은 저장 뒤 id로 한다.
         */
        fun calculate(
            sellerId: Long,
            settlementDate: LocalDate,
            entries: List<LedgerEntry>,
            carryOverIn: Long,
            payoutDate: LocalDate,
            now: LocalDateTime,
        ): Settlement {
            val cutoff = settlementDate.minusDays(1)
            entries.forEach {
                check(it.sellerId == sellerId) { "다른 판매자의 원장이다: ${it.id} 판매자 ${it.sellerId} ≠ $sellerId" }
                check(it.settlementId == null) { "이미 정산된 원장이다: ${it.id} → ${it.settlementId}" }
                val settleable = checkNotNull(it.settleableDate) { "정산 가능일이 없는 원장이다: ${it.id}" }
                check(!settleable.isAfter(cutoff)) { "정산 가능일이 $cutoff 뒤인 원장이다: ${it.id} $settleable" }
            }
            val sale = entries.filter { it.type == LedgerEntryType.SALE }.sumOf { it.amount }
            val refund = entries.filter { it.type == LedgerEntryType.REFUND }.sumOf { it.amount }
            val commission = entries.sumOf { it.commissionAmount }
            val net = sale + refund - commission - carryOverIn
            return Settlement(
                sellerId = sellerId,
                settlementDate = settlementDate,
                saleAmount = sale,
                refundAmount = refund,
                commissionAmount = commission,
                entryCount = entries.size,
                carryOverIn = carryOverIn,
                payoutAmount = maxOf(net, 0),
                carryOverOut = maxOf(-net, 0),
                payoutDate = payoutDate,
                calculatedAt = now,
            )
        }
    }
}

enum class SettlementStatus {
    /** 정산 Job이 계산해 저장했다. 지급 Job을 기다린다 */
    CALCULATED,

    /** 모의 지급 끝. 이 뒤로 바뀌지 않는다 */
    PAID,
}
