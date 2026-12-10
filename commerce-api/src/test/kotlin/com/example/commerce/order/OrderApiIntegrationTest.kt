package com.example.commerce.order

import com.example.commerce.MySqlTestcontainersConfig
import com.example.commerce.coupon.domain.CouponIssueRepository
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
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post

/**
 * 주문 → 모의 결제 → 부분 환불·구매확정을 API로 태워 금액과 상태 코드를 본다. 금액 규칙의 세부는 OrderTest가 맡는다.
 */
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop", "commerce.outbox.relay.enabled=false"])
@AutoConfigureMockMvc
@Import(MySqlTestcontainersConfig::class)
class OrderApiIntegrationTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val fixtures: OrderFixtures,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
) : FunSpec({
    fun post(path: String, body: String): ResultActionsDsl =
        mockMvc.post(path) {
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    fun ResultActionsDsl.json(): String = andReturn().response.contentAsString

    fun placeSample(scene: OrderFixtures.Scene, userId: Long, sellerIssue: Long, cartIssue: Long): ResultActionsDsl =
        post(
            "/orders",
            """
            {"userId":$userId,"cartCouponIssueId":$cartIssue,"items":[
              {"productId":${scene.productA1},"quantity":1,"couponIssueId":$sellerIssue},
              {"productId":${scene.productA2},"quantity":2},
              {"productId":${scene.productB},"quantity":3}]}
            """.trimIndent(),
        )

    test("주문 → 결제 → 부분 환불 → 구매확정, 확정 뒤 환불까지") {
        val scene = fixtures.scene()
        val userId = 1L
        val body = placeSample(scene, userId, fixtures.issue(scene.sellerCoupon, userId), fixtures.issue(scene.cartCoupon, userId)).andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("PENDING_PAYMENT") }
            jsonPath("$.paymentAmount") { value(102_000) }
        }.json()
        JsonPath.read<List<Int>>(body, "$.items[*].cartDiscountAmount") shouldBe listOf(1_261, 934, 2_805)
        JsonPath.read<List<Int>>(body, "$.items[*].paidAmount") shouldBe listOf(25_739, 19_066, 57_195)
        val orderId = JsonPath.read<Int>(body, "$.orderId")
        val (itemA1, _, itemB) = JsonPath.read<List<Int>>(body, "$.items[*].orderItemId")

        post("/orders/$orderId/payment", """{"userId":$userId,"amount":100000}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PAYMENT_AMOUNT_MISMATCH") }
        }
        post("/orders/$orderId/payment", """{"userId":$userId,"amount":102000}""").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("PAID") }
        }

        post("/orders/$orderId/items/$itemB/refunds", """{"userId":$userId,"quantity":1}""").andExpect {
            status { isOk() }
            jsonPath("$.refundAmount") { value(19_065) }
        }
        post("/orders/$orderId/items/$itemB/refunds", """{"userId":$userId,"quantity":3}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("REFUND_QUANTITY_EXCEEDED") }
        }

        post("/orders/$orderId/items/$itemA1/confirmation", """{"userId":$userId}""").andExpect {
            status { isOk() }
            jsonPath("$.items[0].confirmed") { value(true) }
        }
        post("/orders/$orderId/items/$itemA1/confirmation", """{"userId":$userId}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ALREADY_CONFIRMED") }
        }
        // 구매확정 뒤 환불(반품)도 받는다. 이미 정산됐다면 정산 쪽이 상계한다(PR2~3)
        post("/orders/$orderId/items/$itemA1/refunds", """{"userId":$userId,"quantity":1}""").andExpect {
            status { isOk() }
            jsonPath("$.refundAmount") { value(25_739) }
        }

        // 남의 주문은 없는 주문처럼 답한다
        post("/orders/$orderId/items/$itemB/refunds", """{"userId":2,"quantity":1}""").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("ORDER_NOT_FOUND") }
        }
    }

    test("남의 쿠폰·이미 쓴 쿠폰은 쓸 수 없고, 주문을 전부 환불하면 쿠폰을 돌려받는다") {
        val scene = fixtures.scene()
        val userId = 3L
        val sellerIssue = fixtures.issue(scene.sellerCoupon, userId)
        val cartIssue = fixtures.issue(scene.cartCoupon, userId)

        placeSample(scene, 4L, sellerIssue, cartIssue).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("COUPON_NOT_USABLE") }
        }

        val body = placeSample(scene, userId, sellerIssue, cartIssue).andExpect { status { isCreated() } }.json()
        val orderId = JsonPath.read<Int>(body, "$.orderId")
        couponIssueRepository.findById(cartIssue).get().usedOrderId shouldBe orderId.toLong()
        placeSample(scene, userId, sellerIssue, cartIssue).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("COUPON_NOT_USABLE") }
        }

        post("/orders/$orderId/payment", """{"userId":$userId,"amount":102000}""").andExpect { status { isOk() } }
        val itemIds = JsonPath.read<List<Int>>(body, "$.items[*].orderItemId")
        val quantities = listOf(1, 2, 3)
        itemIds.zip(quantities).forEach { (itemId, quantity) ->
            post("/orders/$orderId/items/$itemId/refunds", """{"userId":$userId,"quantity":$quantity}""").andExpect { status { isOk() } }
        }

        couponIssueRepository.findById(sellerIssue).get().usedOrderId shouldBe null
        couponIssueRepository.findById(cartIssue).get().usedOrderId shouldBe null
        placeSample(scene, userId, sellerIssue, cartIssue).andExpect { status { isCreated() } }
    }
})
