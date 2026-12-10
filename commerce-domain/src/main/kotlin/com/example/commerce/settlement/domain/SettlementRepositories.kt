package com.example.commerce.settlement.domain

import org.springframework.data.jpa.repository.JpaRepository
import java.time.LocalDate

interface SettlementRepository : JpaRepository<Settlement, Long> {
    fun existsBySellerIdAndSettlementDate(sellerId: Long, settlementDate: LocalDate): Boolean

    fun findBySettlementDate(settlementDate: LocalDate): List<Settlement>
}

interface SellerCarryOverRepository : JpaRepository<SellerCarryOver, Long> {
    /** 아직 소멸하지 않은 이월. 정산이 매번 전부 빼 가므로 보통 0~1개다 */
    fun findBySellerIdAndConsumedSettlementIdIsNullOrderByIdAsc(sellerId: Long): List<SellerCarryOver>
}
