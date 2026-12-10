package com.example.commerce.coupon.api

import com.example.commerce.coupon.MySqlTestcontainersConfig
import com.example.commerce.coupon.RedisTestcontainersConfig
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import com.jayway.jsonpath.JsonPath
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post

/**
 * 설정한 발급 방식(application.yml의 C_REDIS_LUA)으로 실제 발급까지 태워, 결과마다 상태 코드가 맞게 나가는지 본다.
 * 매핑 자체의 세부 검증은 CouponIssueControllerTest가 맡는다.
 */
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@AutoConfigureMockMvc
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class)
class CouponIssueApiIntegrationTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val couponRepository: CouponRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
) : FunSpec({

    fun postIssue(couponId: Long, userId: Long) =
        mockMvc.post("/coupons/$couponId/issues") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"userId":$userId}"""
        }

    test("1장짜리 쿠폰: 발급 201 → 같은 사용자 409 ALREADY_ISSUED → 다른 사용자 409 SOLD_OUT, 없는 쿠폰 404") {
        val couponId = couponRepository.save(Coupon(name = "API 1장", totalQuantity = 1)).id!!
        val (first, second) = 1L to 2L

        val body = postIssue(couponId, first).andExpect {
            status { isCreated() }
            jsonPath("$.code") { value("ISSUED") }
        }.andReturn().response.contentAsString
        // 응답의 발급 ID가 실제로 저장된 행을 가리키는지
        val couponIssueId = JsonPath.read<Number>(body, "$.couponIssueId").toLong()
        couponIssueRepository.findById(couponIssueId).get().userId shouldBe first

        postIssue(couponId, first).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ALREADY_ISSUED") }
        }
        postIssue(couponId, second).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("SOLD_OUT") }
        }
        postIssue(Long.MAX_VALUE, first).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("COUPON_NOT_FOUND") }
        }

        couponIssueRepository.countByCouponId(couponId) shouldBe 1L
    }
})
