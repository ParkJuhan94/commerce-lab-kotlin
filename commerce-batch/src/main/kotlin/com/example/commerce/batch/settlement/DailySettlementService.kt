package com.example.commerce.batch.settlement

import com.example.commerce.settlement.domain.BusinessCalendar
import com.example.commerce.settlement.domain.LedgerEntry
import com.example.commerce.settlement.domain.LedgerEntryRepository
import com.example.commerce.settlement.domain.SellerCarryOver
import com.example.commerce.settlement.domain.SellerCarryOverRepository
import com.example.commerce.settlement.domain.Settlement
import com.example.commerce.settlement.domain.SettlementRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 판매자 한 명의 일 정산. `dailySettlementJob`의 Processor가 [calculate], Writer가 [save]를 부른다(둘 다 chunk 트랜잭션 안).
 *
 * 재실행·restart 멱등: 그 판매자의 그날 정산이 이미 있으면 건너뛰고, 묶인 원장(`settlement_id` 있음)은 다시 읽지 않는다.
 * 마지막으로 `(seller_id, settlement_date)` 유니크가 막는다. 정산 뒤 늦게 정산 가능해진 원장은 다음 날 정산이 잡는다.
 */
@Component
class DailySettlementService(
    private val ledgerEntryRepository: LedgerEntryRepository,
    private val settlementRepository: SettlementRepository,
    private val carryOverRepository: SellerCarryOverRepository,
    private val clock: Clock,
    @Value("\${commerce.settlement.payout-business-days:2}") private val payoutBusinessDays: Int,
) {
    fun calculate(sellerId: Long, settlementDate: LocalDate): SellerSettlement? {
        if (settlementRepository.existsBySellerIdAndSettlementDate(sellerId, settlementDate)) return null
        val entries = ledgerEntryRepository.findUnsettled(sellerId, settlementDate.minusDays(1))
        if (entries.isEmpty()) return null
        val carryOvers = carryOverRepository.findBySellerIdAndConsumedSettlementIdIsNullOrderByIdAsc(sellerId)
        val settlement = Settlement.calculate(
            sellerId = sellerId,
            settlementDate = settlementDate,
            entries = entries,
            carryOverIn = carryOvers.sumOf { it.amount },
            payoutDate = BusinessCalendar.plusBusinessDays(settlementDate, payoutBusinessDays),
            now = now(),
        )
        return SellerSettlement(settlement, entries, carryOvers)
    }

    /** 정산 저장 → 원장에 정산 id 표시 → 받은 이월 소멸 → 모자라면 새 이월 */
    fun save(items: List<SellerSettlement>) {
        items.forEach { (settlement, entries, carryOvers) ->
            val saved = settlementRepository.save(settlement)
            val id = saved.id!!
            entries.forEach { it.assignSettlement(id) }
            carryOvers.forEach { it.consume(id) }
            if (saved.carryOverOut > 0) {
                carryOverRepository.save(SellerCarryOver(saved.sellerId, saved.carryOverOut, id, now()))
            }
        }
    }

    private fun now(): LocalDateTime = LocalDateTime.now(clock)
}

/** Processor가 계산하고 Writer가 저장할 한 판매자 몫. 원장·이월은 같은 트랜잭션에서 읽은 관리 상태 엔티티다 */
data class SellerSettlement(
    val settlement: Settlement,
    val entries: List<LedgerEntry>,
    val carryOvers: List<SellerCarryOver>,
)
