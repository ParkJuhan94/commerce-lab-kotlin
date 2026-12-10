package com.example.commerce.order.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.random.Random

class OrderPricingTest : FunSpec({
    test("금액 비례로 나누고, 남은 원은 금액이 가장 큰 항목에 준다") {
        // 27000·20000·60000에 5000원: 비례 몫 1261·934·2803(합 4998), 남은 2원은 60000 항목으로
        OrderPricing.allocate(5_000, listOf(27_000, 20_000, 60_000)) shouldBe listOf(1_261L, 934L, 2_805L)
    }

    test("금액이 같으면 앞 항목이 남은 원을 받는다") {
        OrderPricing.allocate(100, listOf(1_000, 1_000, 1_000)) shouldBe listOf(34L, 33L, 33L)
    }

    test("남은 원을 가장 큰 항목이 다 받을 수 없으면 다음으로 큰 항목에 넘긴다") {
        // 비례 몫은 모두 0원, 남은 2원을 1원짜리 항목 하나가 다 받으면 할인이 금액을 넘는다
        OrderPricing.allocate(2, listOf(1, 1, 1)) shouldBe listOf(1L, 1L, 0L)
    }

    test("무작위 입력에서도 몫의 합은 할인액이고 각 몫은 항목 금액 이하다") {
        val random = Random(42)
        repeat(10_000) {
            val weights = List(random.nextInt(1, 8)) { random.nextLong(0, 200_000) }.let { if (it.sum() == 0L) it + 1L else it }
            val total = random.nextLong(0, weights.sum() + 1)
            val shares = OrderPricing.allocate(total, weights)
            shares.sum() shouldBe total
            shares.zip(weights).forEach { (share, weight) -> (share in 0..weight) shouldBe true }
        }
    }
})
