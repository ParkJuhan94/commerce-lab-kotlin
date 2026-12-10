package com.example.commerce.common

/**
 * 커머스 규칙 위반. 도메인은 HTTP를 모르므로 [error]만 정하고, 상태 코드는 API 쪽이 정한다.
 */
class CommerceException(val error: CommerceError, message: String) : RuntimeException(message)

enum class CommerceError {
    INVALID_REQUEST,
    PRODUCT_NOT_FOUND,
    ORDER_NOT_FOUND,
    ORDER_ITEM_NOT_FOUND,

    /** 남의 쿠폰, 이미 쓴 쿠폰, 쓸 수 없는 범위·판매자의 쿠폰 */
    COUPON_NOT_USABLE,
    INVALID_ORDER_STATUS,
    PAYMENT_AMOUNT_MISMATCH,
    REFUND_QUANTITY_EXCEEDED,
    ALREADY_CONFIRMED,
    ITEM_FULLY_REFUNDED,
}

internal fun fail(error: CommerceError, message: String): Nothing = throw CommerceException(error, message)
