package com.example.commerce.order.api

import com.example.commerce.order.application.OrderService
import com.example.commerce.order.application.PlaceOrderCommand
import com.example.commerce.order.domain.ItemRefund
import com.example.commerce.order.domain.Order
import com.example.commerce.order.domain.OrderItem
import com.example.commerce.order.domain.OrderStatus
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * 주문 API. 주문(결제 대기) → 모의 결제 승인 → 항목 단위 부분 환불·구매확정.
 * 인증이 없는 실습이라 userId를 본문으로 받는다. 실제 서비스라면 인증 정보에서 꺼낸다.
 */
@RestController
class OrderController(private val orderService: OrderService) {
    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    fun place(@RequestBody request: PlaceOrderRequest): OrderResponse =
        OrderResponse.from(
            orderService.place(
                PlaceOrderCommand(
                    userId = request.userId,
                    lines = request.items.map { PlaceOrderCommand.Line(it.productId, it.quantity, it.couponIssueId) },
                    cartCouponIssueId = request.cartCouponIssueId,
                ),
            ),
        )

    @PostMapping("/orders/{orderId}/payment")
    fun pay(@PathVariable orderId: Long, @RequestBody request: PayRequest): OrderResponse =
        OrderResponse.from(orderService.pay(orderId, request.userId, request.amount))

    @PostMapping("/orders/{orderId}/items/{orderItemId}/refunds")
    fun refund(@PathVariable orderId: Long, @PathVariable orderItemId: Long, @RequestBody request: RefundRequest): RefundResponse =
        RefundResponse.from(orderService.refund(orderId, orderItemId, request.userId, request.quantity))

    @PostMapping("/orders/{orderId}/items/{orderItemId}/confirmation")
    fun confirm(@PathVariable orderId: Long, @PathVariable orderItemId: Long, @RequestBody request: UserRequest): OrderResponse =
        OrderResponse.from(orderService.confirm(orderId, orderItemId, request.userId))
}

data class PlaceOrderRequest(val userId: Long, val items: List<Item>, val cartCouponIssueId: Long? = null) {
    data class Item(val productId: Long, val quantity: Int, val couponIssueId: Long? = null)
}

data class PayRequest(val userId: Long, val amount: Long)

data class RefundRequest(val userId: Long, val quantity: Int)

data class UserRequest(val userId: Long)

data class OrderResponse(
    val orderId: Long,
    val status: OrderStatus,
    val paymentAmount: Long,
    val cartDiscountAmount: Long,
    val items: List<Item>,
) {
    data class Item(
        val orderItemId: Long,
        val productId: Long,
        val sellerId: Long,
        val unitPrice: Long,
        val quantity: Int,
        val productDiscountAmount: Long,
        val cartDiscountAmount: Long,
        val paidAmount: Long,
        val refundedQuantity: Int,
        val refundedAmount: Long,
        val confirmed: Boolean,
    ) {
        companion object {
            fun from(item: OrderItem) = Item(
                orderItemId = item.id!!,
                productId = item.productId,
                sellerId = item.sellerId,
                unitPrice = item.unitPrice,
                quantity = item.quantity,
                productDiscountAmount = item.productDiscountAmount,
                cartDiscountAmount = item.cartDiscountAmount,
                paidAmount = item.paidAmount,
                refundedQuantity = item.refundedQuantity,
                refundedAmount = item.refundedAmount,
                confirmed = item.isConfirmed,
            )
        }
    }

    companion object {
        fun from(order: Order) = OrderResponse(
            orderId = order.id!!,
            status = order.status,
            paymentAmount = order.paymentAmount,
            cartDiscountAmount = order.cartDiscountAmount,
            items = order.items.map(Item::from),
        )
    }
}

data class RefundResponse(val orderItemId: Long, val quantity: Int, val refundAmount: Long) {
    companion object {
        fun from(refund: ItemRefund) = RefundResponse(refund.orderItemId, refund.quantity, refund.refundAmount)
    }
}
