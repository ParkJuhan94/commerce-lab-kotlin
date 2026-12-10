package com.example.commerce.settlement.application

import com.example.commerce.order.domain.ItemConfirmed
import com.example.commerce.order.domain.ItemRefund
import com.example.commerce.order.domain.OrderEvent
import com.example.commerce.order.domain.PaymentCompleted
import com.example.commerce.product.domain.CategoryRepository
import com.example.commerce.settlement.domain.LedgerEntry
import com.example.commerce.settlement.domain.LedgerEntryRepository
import com.example.commerce.settlement.domain.LedgerEntryType
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDateTime

/**
 * 주문 이벤트를 정산 원장으로 옮겨 쓴다. 정산은 Order 엔티티를 읽지 않고 이벤트 값과 원장만 본다.
 * 같은 이벤트가 두 번 와도 원장은 한 번만 쌓인다: 먼저 `(event_id, order_item_id)`로 있는지 보고,
 * 동시에 두 번 들어오는 경우는 유니크 제약이 마지막으로 막는다.
 * 릴레이가 아웃박스 처리 표시와 같은 트랜잭션에서 부른다(MANDATORY).
 */
@Service
class SettlementLedgerRecorder(
    private val ledgerEntryRepository: LedgerEntryRepository,
    private val categoryRepository: CategoryRepository,
    private val clock: Clock,
) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(eventId: Long, event: OrderEvent) {
        when (event) {
            is PaymentCompleted -> recordSale(eventId, event)
            is ItemRefund -> recordRefund(eventId, event)
            is ItemConfirmed -> markConfirmed(event)
        }
    }

    /** 항목마다 판매 한 줄. 요율은 원장에 쓰는 지금의 카테고리 요율을 복사한다 */
    private fun recordSale(eventId: Long, event: PaymentCompleted) {
        val rates = categoryRepository.findAllById(event.items.map { it.categoryId }.toSet()).associate { it.id!! to it.commissionRateBp }
        event.items.forEach { item ->
            if (ledgerEntryRepository.existsByEventIdAndOrderItemId(eventId, item.orderItemId)) return@forEach
            val rate = checkNotNull(rates[item.categoryId]) { "카테고리가 없다: ${item.categoryId}" }
            ledgerEntryRepository.save(
                LedgerEntry.sale(
                    eventId = eventId,
                    orderId = event.orderId,
                    orderItemId = item.orderItemId,
                    sellerId = item.sellerId,
                    categoryId = item.categoryId,
                    baseAmount = item.settlementBaseAmount,
                    commissionRateBp = rate,
                    occurredAt = event.occurredAt,
                    recordedAt = now(),
                ),
            )
        }
    }

    /**
     * 환불 한 줄. 정산 가능일은
     * - 확정 뒤 환불: 환불일(그날 정산에서 상계)
     * - 확정 전 환불: 비워 두고 구매확정 때 판매와 함께 채운다
     * - 확정 전에 전부 환불: 그 항목의 비어 있는 원장 전부를 환불일로 채운다(판매 + 환불 = 0원, 수수료도 0원)
     */
    private fun recordRefund(eventId: Long, event: ItemRefund) {
        if (ledgerEntryRepository.existsByEventIdAndOrderItemId(eventId, event.orderItemId)) return
        val entries = ledgerEntryRepository.findByOrderItemIdOrderByIdAsc(event.orderItemId)
        // 아웃박스를 id 순서로 처리하므로 판매가 먼저 쌓여 있어야 한다. 없으면 순서가 깨진 것이라 멈춘다
        val sale = checkNotNull(entries.find { it.type == LedgerEntryType.SALE }) { "판매 원장이 없는 환불이다: 항목 ${event.orderItemId}" }
        val refundDate = event.occurredAt.toLocalDate()
        val refund = ledgerEntryRepository.save(
            LedgerEntry.refund(
                eventId = eventId,
                sale = sale,
                priorRefunds = entries.filter { it.type == LedgerEntryType.REFUND },
                refundedBaseAmount = event.refundedBaseAmount,
                occurredAt = event.occurredAt,
                recordedAt = now(),
                settleableDate = if (event.itemConfirmed) refundDate else null,
            ),
        )
        if (event.itemFullyRefunded && !event.itemConfirmed) {
            (entries + refund).filter { it.settleableDate == null }.forEach { it.markSettleable(refundDate) }
        }
    }

    /** 구매확정: 그 항목의 판매·확정 전 환불에 정산 가능일(확정일)을 채운다. 다시 와도 채울 것이 없어 그대로다 */
    private fun markConfirmed(event: ItemConfirmed) {
        val entries = ledgerEntryRepository.findByOrderItemIdOrderByIdAsc(event.orderItemId)
        check(entries.any { it.type == LedgerEntryType.SALE }) { "판매 원장이 없는 구매확정이다: 항목 ${event.orderItemId}" }
        entries.filter { it.settleableDate == null }.forEach { it.markSettleable(event.occurredAt.toLocalDate()) }
    }

    private fun now(): LocalDateTime = LocalDateTime.now(clock)
}
