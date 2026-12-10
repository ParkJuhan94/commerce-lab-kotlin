package com.example.commerce.settlement.domain

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.time.LocalDate

interface LedgerEntryRepository : JpaRepository<LedgerEntry, Long> {
    fun existsByEventIdAndOrderItemId(eventId: Long, orderItemId: Long): Boolean

    fun findByOrderItemIdOrderByIdAsc(orderItemId: Long): List<LedgerEntry>

    /** 정산 Job: 판매자 [sellerId]의 원장 중 정산 가능일 ≤ [cutoff]이면서 아직 정산에 묶이지 않은 것 */
    @Query(
        "select e from LedgerEntry e where e.sellerId = :sellerId and e.settleableDate <= :cutoff and e.settlementId is null order by e.id",
    )
    fun findUnsettled(sellerId: Long, cutoff: LocalDate): List<LedgerEntry>
}
