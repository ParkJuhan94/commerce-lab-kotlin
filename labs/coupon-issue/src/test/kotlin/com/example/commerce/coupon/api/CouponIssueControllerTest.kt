package com.example.commerce.coupon.api

import com.example.commerce.coupon.issue.CouponIssuer
import com.example.commerce.coupon.issue.IssueResult
import com.example.commerce.coupon.issue.IssueStrategy
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post

/**
 * 발급 결과 → HTTP 응답 매핑만 본다. 발급 방식은 MockK 목으로 바꿔 끼운다(springmockk 없이 @TestConfiguration 빈으로 등록).
 * 실제 발급까지 태우는 확인은 CouponIssueApiIntegrationTest가 맡는다.
 */
@ApplyExtension(SpringExtension::class)
@WebMvcTest(CouponIssueController::class)
@Import(CouponIssueControllerTest.MockIssuerConfig::class)
class CouponIssueControllerTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val issuer: CouponIssuer,
) : FunSpec({

    fun postIssue(couponId: Long, body: String) =
        mockMvc.post("/coupons/$couponId/issues") {
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    test("Issued → 201, code ISSUED와 발급 ID") {
        every { issuer.issue(1, 7) } returns IssueResult.Issued(couponIssueId = 42)

        postIssue(1, """{"userId":7}""").andExpect {
            status { isCreated() }
            jsonPath("$.code") { value("ISSUED") }
            jsonPath("$.couponIssueId") { value(42) }
        }
    }

    listOf(
        Triple(IssueResult.SoldOut, 409, "SOLD_OUT"),
        Triple(IssueResult.AlreadyIssued, 409, "ALREADY_ISSUED"),
        Triple(IssueResult.CouponNotFound, 404, "COUPON_NOT_FOUND"),
    ).forEach { (result, expectedStatus, expectedCode) ->
        test("$result → $expectedStatus, code $expectedCode, 발급 ID 없음") {
            every { issuer.issue(2, 7) } returns result

            postIssue(2, """{"userId":7}""").andExpect {
                status { isEqualTo(expectedStatus) }
                jsonPath("$.code") { value(expectedCode) }
                jsonPath("$.couponIssueId") { doesNotExist() }
            }
        }
    }

    test("userId가 없으면 400이고 발급을 시도하지 않는다") {
        postIssue(3, "{}").andExpect { status { isBadRequest() } }

        verify(exactly = 0) { issuer.issue(3, any()) }
    }
}) {
    @TestConfiguration
    class MockIssuerConfig {
        /** 컨트롤러는 설정값(C_REDIS_LUA)과 strategy가 같은 구현체를 고르므로 목도 같은 값을 돌려준다 */
        @Bean
        fun couponIssuer(): CouponIssuer = mockk { every { strategy } returns IssueStrategy.C_REDIS_LUA }
    }
}
