package com.example.commerce.settlement.domain

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.random.Random

private val NOW: LocalDateTime = LocalDateTime.of(2026, 12, 10, 12, 0)

private fun sale(baseAmount: Long, rateBp: Int) = LedgerEntry.sale(
    eventId = 1,
    orderId = 1,
    orderItemId = 1,
    sellerId = 1,
    categoryId = 1,
    baseAmount = baseAmount,
    commissionRateBp = rateBp,
    occurredAt = NOW,
    recordedAt = NOW,
)

private fun refundOf(sale: LedgerEntry, prior: List<LedgerEntry>, base: Long, eventId: Long = 2) =
    LedgerEntry.refund(eventId, sale, prior, base, NOW, NOW, settleableDate = null)

class LedgerEntryTest : FunSpec({
    test("판매 수수료는 항목마다 원 미만을 버리고, 요율을 복사해 둔다") {
        sale(27_000, 700).run {
            commissionAmount shouldBe 1_890
            commissionRateBp shouldBe 700
            sellerAmount shouldBe 25_110
        }
        sale(19_999, 1_000).commissionAmount shouldBe 1_999 // 1,999.9 → 1,999
        sale(9, 1_300).commissionAmount shouldBe 1 // 1.17 → 1
    }

    test("환불 수수료는 누적 비례라, 나눠 환불해도 전부 환불하면 원 수수료가 정확히 돌아간다") {
        val sale = sale(100, 1_000) // 수수료 10원
        val refunds = mutableListOf<LedgerEntry>()
        listOf(33L, 33L, 34L).forEach { refunds += refundOf(sale, refunds.toList(), it, eventId = 10L + refunds.size) }

        // 회차마다 따로 버리면 3.3 → 3, 3.3 → 3, 3.4 → 3으로 9원만 돌아간다. 누적이면 3 → 6 → 10
        refunds.map { -it.commissionAmount } shouldBe listOf(3L, 3L, 4L)
        refunds.sumOf { it.amount } shouldBe -100
        refunds.sumOf { it.commissionAmount } shouldBe -10
    }

    test("무작위로 나눠 환불해도 누적 환급 ≤ 원 수수료, 전부 환불하면 금액·수수료 합이 0원") {
        val random = Random(11)
        repeat(5_000) {
            val base = random.nextLong(0, 2_000_000)
            val sale = sale(base, random.nextInt(0, LedgerEntry.BASIS_POINTS + 1))
            val refunds = mutableListOf<LedgerEntry>()
            var left = base
            while (left > 0) {
                val part = if (random.nextInt(4) == 0) left else random.nextLong(0, left + 1)
                refunds += refundOf(sale, refunds.toList(), part, eventId = 10L + refunds.size)
                left -= part
                (-refunds.sumOf { it.commissionAmount } <= sale.commissionAmount) shouldBe true
            }
            (sale.amount + refunds.sumOf { it.amount }) shouldBe 0
            (sale.commissionAmount + refunds.sumOf { it.commissionAmount }) shouldBe 0
        }
    }

    test("기준금액이 0원인 판매(판매자 부담 할인이 판매가 전부)는 수수료도 환급도 0원") {
        val sale = sale(0, 1_000)
        sale.commissionAmount shouldBe 0
        refundOf(sale, emptyList(), 0).commissionAmount shouldBe 0
    }

    test("판매 기준금액을 넘는 환불은 원장에 쌓이지 않는다") {
        val sale = sale(1_000, 1_000)
        val first = refundOf(sale, emptyList(), 600)
        shouldThrow<IllegalStateException> { refundOf(sale, listOf(first), 401) }
    }

    test("정산 가능일과 정산 id는 한 번만 채워지고, 정산 가능일 없이는 정산에 묶을 수 없다") {
        val entry = sale(1_000, 1_000)
        shouldThrow<IllegalStateException> { entry.assignSettlement(1) }

        entry.markSettleable(LocalDate.of(2026, 12, 10))
        shouldThrow<IllegalStateException> { entry.markSettleable(LocalDate.of(2026, 12, 11)) }

        entry.assignSettlement(1)
        shouldThrow<IllegalStateException> { entry.assignSettlement(2) }
    }
})
