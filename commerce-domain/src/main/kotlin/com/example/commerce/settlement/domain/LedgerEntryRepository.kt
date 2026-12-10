package com.example.commerce.settlement.domain

import org.springframework.data.jpa.repository.JpaRepository

interface LedgerEntryRepository : JpaRepository<LedgerEntry, Long> {
    fun existsByEventIdAndOrderItemId(eventId: Long, orderItemId: Long): Boolean

    fun findByOrderItemIdOrderByIdAsc(orderItemId: Long): List<LedgerEntry>
}
