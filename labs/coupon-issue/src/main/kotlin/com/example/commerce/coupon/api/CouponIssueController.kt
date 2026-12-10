package com.example.commerce.coupon.api

import com.example.commerce.coupon.issue.CouponIssuer
import com.example.commerce.coupon.issue.IssueResult
import com.example.commerce.coupon.issue.IssueStrategy
import com.fasterxml.jackson.annotation.JsonInclude
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

/**
 * 쿠폰 발급 API. 발급 방식은 `coupon.issue.strategy` 설정으로 하나만 고른다.
 * - 실험용 방식 선택이 API 계약에 섞이지 않게 요청 파라미터로 받지 않는다
 * - 설정한 방식의 구현체가 없으면 기동할 때 실패한다(요청이 들어온 뒤에 알게 되지 않게)
 * - userId는 인증이 없어 요청 본문으로 받는다. 실제 서비스라면 인증 정보에서 꺼낸다
 */
@RestController
class CouponIssueController(
    issuers: List<CouponIssuer>,
    @Value("\${coupon.issue.strategy}") strategy: IssueStrategy,
) {
    private val issuer: CouponIssuer = issuers.singleOrNull { it.strategy == strategy }
        ?: error("발급 방식 $strategy 의 구현체가 하나가 아니다: ${issuers.map { it.strategy }}")

    /** 발급 결과마다 상태 코드가 달라 모니터링에서 상태 코드만으로 매진·중복을 구분할 수 있다 */
    @PostMapping("/coupons/{couponId}/issues")
    fun issue(@PathVariable couponId: Long, @RequestBody request: IssueCouponRequest): ResponseEntity<IssueCouponResponse> =
        when (val result = issuer.issue(couponId, request.userId)) {
            is IssueResult.Issued -> respond(HttpStatus.CREATED, IssueCode.ISSUED, result.couponIssueId)
            IssueResult.SoldOut -> respond(HttpStatus.CONFLICT, IssueCode.SOLD_OUT)
            IssueResult.AlreadyIssued -> respond(HttpStatus.CONFLICT, IssueCode.ALREADY_ISSUED)
            IssueResult.CouponNotFound -> respond(HttpStatus.NOT_FOUND, IssueCode.COUPON_NOT_FOUND)
        }

    private fun respond(status: HttpStatus, code: IssueCode, couponIssueId: Long? = null) =
        ResponseEntity.status(status).body(IssueCouponResponse(code, couponIssueId))
}

data class IssueCouponRequest(val userId: Long)

/** 매진·이미 발급은 둘 다 409라, 본문의 code로 구분한다 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class IssueCouponResponse(val code: IssueCode, val couponIssueId: Long? = null)

enum class IssueCode {
    ISSUED,
    SOLD_OUT,
    ALREADY_ISSUED,
    COUPON_NOT_FOUND,
}
