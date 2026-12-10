package com.example.commerce.order.domain

import java.time.LocalDateTime

/**
 * 주문 쪽이 바깥(정산)에 알리는 사실. 주문 서비스가 상태를 바꾼 트랜잭션 안에서 아웃박스에 남기고,
 * 폴링 릴레이가 정산 원장으로 옮겨 쓴다. 정산은 Order 엔티티를 모르고 이 값만 읽는다.
 */
sealed interface OrderEvent {
    val orderId: Long
    val occurredAt: LocalDateTime
}

/** 결제 승인. 항목마다 정산 원장의 판매(SALE) 항목이 된다 */
data class PaymentCompleted(
    override val orderId: Long,
    override val occurredAt: LocalDateTime,
    val items: List<Item>,
) : OrderEvent {
    data class Item(
        val orderItemId: Long,
        val sellerId: Long,
        val categoryId: Long,
        val settlementBaseAmount: Long,
        val paidAmount: Long,
    )
}

/**
 * 환불 한 번. 정산 원장의 환불(REFUND) 항목이 된다.
 * [itemConfirmed]·[itemFullyRefunded]는 이 환불 직후 항목 상태다. 정산 쪽이 정산 가능일을 정하는 데 쓴다
 * (확정 뒤 환불은 환불일에 상계, 확정 전에 전부 환불하면 마지막 환불일에 0원으로 정산).
 */
data class ItemRefund(
    override val orderId: Long,
    val orderItemId: Long,
    val sellerId: Long,
    val quantity: Int,
    val refundAmount: Long,
    val refundedBaseAmount: Long,
    val itemConfirmed: Boolean,
    val itemFullyRefunded: Boolean,
    override val occurredAt: LocalDateTime,
) : OrderEvent

/** 항목 구매확정. 정산 원장에서 그 항목의 판매·확정 전 환불이 정산 가능해진다 */
data class ItemConfirmed(
    override val orderId: Long,
    val orderItemId: Long,
    val sellerId: Long,
    override val occurredAt: LocalDateTime,
) : OrderEvent

/** 아웃박스 `event_type` 칸의 값. 이름을 바꾸면 쌓여 있는 행을 읽지 못하니 바꾸지 않는다 */
enum class OrderEventType(val eventClass: Class<out OrderEvent>) {
    PAYMENT_COMPLETED(PaymentCompleted::class.java),
    ITEM_REFUNDED(ItemRefund::class.java),
    ITEM_CONFIRMED(ItemConfirmed::class.java),
    ;

    companion object {
        fun of(event: OrderEvent): OrderEventType = when (event) {
            is PaymentCompleted -> PAYMENT_COMPLETED
            is ItemRefund -> ITEM_REFUNDED
            is ItemConfirmed -> ITEM_CONFIRMED
        }
    }
}
