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
 * 정산 원장 항목. 한 줄이 한 애그리거트다(정산 요약 Settlement는 PR3).
 *
 * 금액 부호: 판매는 +, 환불은 −. 판매자 몫 = [amount] − [commissionAmount].
 *
 * 지키는 불변식
 * - 금액·요율·수수료는 기록 뒤 바뀌지 않는다(쓰기 한 번)
 * - 같은 이벤트의 같은 주문 항목은 한 번만 쌓인다(`(event_id, order_item_id)` 유니크). 결제 이벤트 하나가 항목마다 한 줄을 만들어서 두 칸 묶음이다
 * - 적용 요율을 복사해 둔다(카테고리 요율이 바뀌어도 지난 원장으로 똑같이 다시 계산할 수 있다). 환불은 판매 때 요율을 쓴다
 * - 수수료는 항목마다 원 미만을 버리고, 환불 때는 누적 비례로 돌려줘서 누적 환급 ≤ 원 수수료, 전부 환불하면 정확히 원 수수료
 * - [settleableDate]·[settlementId]는 비어 있다가 한 번만 채워진다
 */
@Entity
@Table(
    name = "settlement_ledger_entry",
    uniqueConstraints = [UniqueConstraint(name = "uk_ledger_event_item", columnNames = ["event_id", "order_item_id"])],
    indexes = [
        Index(name = "idx_ledger_order_item", columnList = "order_item_id"),
        // 하나로 두 길을 맡는다(PR5에서 PR3 (settleable_date, settlement_id, seller_id)·PR4 (settlement_id)를 대체)
        // - 정산 Job: 아직 정산 안 된(settlement_id IS NULL) 원장을 판매자 순서로(Reader), 판매자 한 명 몫을(Processor). 정산된 이력은 통째로 건너뛴다.
        //   옛 인덱스는 첫 칸이 범위 조건(정산 가능일 ≤ D−1)이라 뒤 칸으로 좁히지 못해, 원장 100만 줄에서 판매자 한 명을 찾는 데 855ms(지금 0.17ms)
        // - 정산 → 묶인 원장(대사 Step, 카테고리별 집계 조회 PR4): 앞 칸 settlement_id
        Index(name = "idx_ledger_settlement_seller", columnList = "settlement_id, seller_id, settleable_date"),
    ],
)
class LedgerEntry private constructor(
    /** 원장을 만든 아웃박스 행 id */
    @Column(name = "event_id", nullable = false)
    val eventId: Long,

    @Column(name = "order_id", nullable = false)
    val orderId: Long,

    @Column(name = "order_item_id", nullable = false)
    val orderItemId: Long,

    @Column(name = "seller_id", nullable = false)
    val sellerId: Long,

    @Column(name = "category_id", nullable = false)
    val categoryId: Long,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    val type: LedgerEntryType,

    /** 정산 기준금액(판매가 − 판매자 부담 할인). 환불은 음수 */
    @Column(nullable = false)
    val amount: Long,

    /** 판매 수수료율(만분율) 복사본 */
    @Column(name = "commission_rate_bp", nullable = false)
    val commissionRateBp: Int,

    /** 판매 수수료. 환불은 돌려주는 수수료라 음수 */
    @Column(name = "commission_amount", nullable = false)
    val commissionAmount: Long,

    /** 주문 쪽에서 일이 일어난 시각(결제·환불). 원장에 쌓인 시각은 [recordedAt] */
    @Column(name = "occurred_at", nullable = false)
    val occurredAt: LocalDateTime,

    @Column(name = "recorded_at", nullable = false)
    val recordedAt: LocalDateTime,

    settleableDate: LocalDate?,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    /**
     * 이 날짜의 다음 날 정산부터 잡힌다. 판매·확정 전 환불은 비어 있다가 구매확정일로 채워지고,
     * 확정 뒤 환불은 만들 때 환불일로 채운다(확정된 정산은 바꾸지 않고 그날 정산에서 상계).
     * 확정 전에 전부 환불한 항목은 마지막 환불일로 채운다(판매 + 환불 = 0원이 그날 정산에 들어간다).
     */
    @Column(name = "settleable_date")
    var settleableDate: LocalDate? = settleableDate
        protected set

    /** 이 항목을 묶은 정산(PR3). 한 번만 채워진다 */
    @Column(name = "settlement_id")
    var settlementId: Long? = null
        protected set

    init {
        when (type) {
            LedgerEntryType.SALE -> check(amount >= 0 && commissionAmount in 0..amount) { "판매 금액·수수료가 잘못됐다: $amount, $commissionAmount" }
            LedgerEntryType.REFUND -> check(amount <= 0 && commissionAmount in amount..0) { "환불 금액·수수료가 잘못됐다: $amount, $commissionAmount" }
        }
        check(commissionRateBp in 0..BASIS_POINTS) { "수수료율은 0~$BASIS_POINTS(만분율)이어야 한다: $commissionRateBp" }
    }

    /** 판매자에게 줄 몫(판매 +, 환불 −) */
    val sellerAmount: Long get() = amount - commissionAmount

    fun markSettleable(date: LocalDate) {
        check(settleableDate == null) { "정산 가능일이 이미 있다: $id → $settleableDate" }
        settleableDate = date
    }

    fun assignSettlement(settlementId: Long) {
        check(this.settlementId == null) { "이미 정산에 묶인 원장 항목이다: $id → ${this.settlementId}" }
        checkNotNull(settleableDate) { "정산 가능일이 없는 원장 항목은 정산할 수 없다: $id" }
        this.settlementId = settlementId
    }

    companion object {
        const val BASIS_POINTS = 10_000

        /** 판매 한 줄. 수수료 = floor(기준금액 × 요율 / 10000), 정산 가능일은 구매확정 때 채운다 */
        fun sale(
            eventId: Long,
            orderId: Long,
            orderItemId: Long,
            sellerId: Long,
            categoryId: Long,
            baseAmount: Long,
            commissionRateBp: Int,
            occurredAt: LocalDateTime,
            recordedAt: LocalDateTime,
        ): LedgerEntry = LedgerEntry(
            eventId = eventId,
            orderId = orderId,
            orderItemId = orderItemId,
            sellerId = sellerId,
            categoryId = categoryId,
            type = LedgerEntryType.SALE,
            amount = baseAmount,
            commissionRateBp = commissionRateBp,
            commissionAmount = Math.multiplyExact(baseAmount, commissionRateBp.toLong()) / BASIS_POINTS,
            occurredAt = occurredAt,
            recordedAt = recordedAt,
            settleableDate = null,
        )

        /**
         * 환불 한 줄. 판매 [sale]의 기준금액 중 [refundedBaseAmount]가 빠진다.
         * 돌려줄 수수료는 누적 비례: `floor(원 수수료 × 누적 환불 기준금액 / 원 기준금액) − 이미 돌려준 수수료`.
         * 회차마다 따로 버리면 전부 환불해도 수수료가 몇 원 남지만, 누적으로 계산하면 정확히 원 수수료가 돌아간다.
         */
        fun refund(
            eventId: Long,
            sale: LedgerEntry,
            priorRefunds: List<LedgerEntry>,
            refundedBaseAmount: Long,
            occurredAt: LocalDateTime,
            recordedAt: LocalDateTime,
            settleableDate: LocalDate?,
        ): LedgerEntry {
            check(sale.type == LedgerEntryType.SALE) { "판매 항목이 아니다: ${sale.id}" }
            check(priorRefunds.all { it.type == LedgerEntryType.REFUND && it.orderItemId == sale.orderItemId }) { "같은 항목의 환불이 아니다" }
            check(refundedBaseAmount >= 0) { "환불 기준금액은 0 이상이어야 한다: $refundedBaseAmount" }
            val cumulativeBase = -priorRefunds.sumOf { it.amount } + refundedBaseAmount
            check(cumulativeBase <= sale.amount) { "누적 환불 기준금액 $cumulativeBase 이 판매 기준금액 ${sale.amount} 을 넘는다" }
            val refundedCommission = -priorRefunds.sumOf { it.commissionAmount }
            val cumulativeCommission = if (sale.amount == 0L) 0 else Math.multiplyExact(sale.commissionAmount, cumulativeBase) / sale.amount
            val commission = cumulativeCommission - refundedCommission
            return LedgerEntry(
                eventId = eventId,
                orderId = sale.orderId,
                orderItemId = sale.orderItemId,
                sellerId = sale.sellerId,
                categoryId = sale.categoryId,
                type = LedgerEntryType.REFUND,
                amount = -refundedBaseAmount,
                commissionRateBp = sale.commissionRateBp,
                commissionAmount = -commission,
                occurredAt = occurredAt,
                recordedAt = recordedAt,
                settleableDate = settleableDate,
            )
        }
    }
}

enum class LedgerEntryType {
    SALE,
    REFUND,
}
