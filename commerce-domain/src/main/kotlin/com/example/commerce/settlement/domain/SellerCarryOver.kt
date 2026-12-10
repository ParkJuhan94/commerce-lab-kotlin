package com.example.commerce.settlement.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.LocalDateTime

/**
 * 판매자 이월금(정산 금액이 음수라 다 못 뺀 금액). 이월 전용 테이블로 둔다(사용자 선택): 언제 생겨 언제 빠졌는지 행으로 남는다.
 *
 * 지키는 불변식
 * - 금액 > 0
 * - 정산 하나가 이월을 하나만 만든다(`origin_settlement_id` 유니크)
 * - 다음 정산에서 한 번만 소멸한다([consumedSettlementId]는 비어 있다가 한 번만 채워진다)
 *
 * 새 원장이 없는 날에는 정산을 만들지 않으므로 이월은 다음 판매가 정산될 때까지 기다린다.
 * 그때까지 남은 금액이 돈 항등식의 "미회수 이월금"이다.
 */
@Entity
@Table(
    name = "seller_carry_over",
    uniqueConstraints = [UniqueConstraint(name = "uk_carry_over_origin", columnNames = ["origin_settlement_id"])],
    indexes = [Index(name = "idx_carry_over_seller_open", columnList = "seller_id, consumed_settlement_id")],
)
class SellerCarryOver(
    @Column(name = "seller_id", nullable = false)
    val sellerId: Long,

    @Column(nullable = false)
    val amount: Long,

    /** 이 이월을 만든 정산 */
    @Column(name = "origin_settlement_id", nullable = false)
    val originSettlementId: Long,

    @Column(name = "created_at", nullable = false)
    val createdAt: LocalDateTime,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    /** 이 이월을 빼 간 정산 */
    @Column(name = "consumed_settlement_id")
    var consumedSettlementId: Long? = null
        protected set

    init {
        check(amount > 0) { "이월금은 0보다 커야 한다: $amount" }
    }

    fun consume(settlementId: Long) {
        check(consumedSettlementId == null) { "이미 소멸한 이월이다: $id → $consumedSettlementId" }
        check(settlementId != originSettlementId) { "이월을 만든 정산이 스스로 빼 갈 수 없다: $id" }
        consumedSettlementId = settlementId
    }
}
