package com.example.commerce.settlement.domain

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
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

    /**
     * 정산 Job Writer(일괄 표시): [ids] 원장에 정산 [settlementId]를 한 문장으로 표시한다. 이미 묶인 행은 건드리지 않으므로
     * 돌려받은 행 수가 [ids] 크기보다 작으면 그사이 누군가 묶은 것이다. 엔티티의 assignSettlement 검사를 거치지 않는 대신 호출하는 쪽이 행 수를 확인한다
     */
    @Modifying
    @Query("update LedgerEntry e set e.settlementId = :settlementId where e.id in :ids and e.settlementId is null")
    fun assignSettlement(settlementId: Long, ids: Collection<Long>): Int
}
