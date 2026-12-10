package com.example.commerce.common

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/** 규칙 위반을 상태 코드 + code로 돌려준다. 같은 409라도 code로 원인을 구분한다 */
@RestControllerAdvice
class CommerceExceptionHandler {
    @ExceptionHandler(CommerceException::class)
    fun handle(e: CommerceException): ResponseEntity<ErrorResponse> =
        ResponseEntity.status(statusOf(e.error)).body(ErrorResponse(e.error, e.message ?: ""))

    private fun statusOf(error: CommerceError): HttpStatus = when (error) {
        CommerceError.INVALID_REQUEST -> HttpStatus.BAD_REQUEST
        CommerceError.PRODUCT_NOT_FOUND, CommerceError.ORDER_NOT_FOUND, CommerceError.ORDER_ITEM_NOT_FOUND -> HttpStatus.NOT_FOUND
        CommerceError.COUPON_NOT_USABLE,
        CommerceError.INVALID_ORDER_STATUS,
        CommerceError.PAYMENT_AMOUNT_MISMATCH,
        CommerceError.REFUND_QUANTITY_EXCEEDED,
        CommerceError.ALREADY_CONFIRMED,
        CommerceError.ITEM_FULLY_REFUNDED,
        -> HttpStatus.CONFLICT
    }
}

data class ErrorResponse(val code: CommerceError, val message: String)
