package com.example.commerce.settlement.domain

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.LocalDate
import java.time.LocalDateTime

private val D: LocalDate = LocalDate.of(2026, 12, 11)
private val NOW: LocalDateTime = D.atTime(1, 0)
private const val SELLER = 1L

private fun sale(orderItemId: Long, base: Long, rateBp: Int = 1_000, settleable: LocalDate? = D.minusDays(1), sellerId: Long = SELLER) =
    LedgerEntry.sale(1, 1, orderItemId, sellerId, 1, base, rateBp, NOW, NOW).apply { settleable?.let(::markSettleable) }

private fun refund(sale: LedgerEntry, base: Long, settleable: LocalDate = D.minusDays(1)) =
    LedgerEntry.refund(2, sale, emptyList(), base, NOW, NOW, settleable)

private fun calculate(entries: List<LedgerEntry>, carryOverIn: Long = 0) =
    Settlement.calculate(SELLER, D, entries, carryOverIn, payoutDate = D.plusDays(2), now = NOW)

class SettlementTest : FunSpec({
    test("원장 판매·환불·수수료를 더해 판매자 몫을 지급액으로 한다") {
        val a = sale(1, 27_000, 700) // 수수료 1,890
        val b = sale(2, 60_000) // 수수료 6,000
        val s = calculate(listOf(a, b, refund(b, 20_000))) // 환불 −20,000 / 수수료 −2,000

        s.saleAmount shouldBe 87_000
        s.refundAmount shouldBe -20_000
        s.commissionAmount shouldBe 5_890
        s.entryCount shouldBe 3
        s.ledgerSellerAmount shouldBe 61_110
        s.payoutAmount shouldBe 61_110
        s.carryOverOut shouldBe 0
        s.status shouldBe SettlementStatus.CALCULATED
    }

    test("판매자 몫이 음수면 지급 0원, 모자란 금액을 넘기고, 받은 이월은 다음 정산에서 뺀다") {
        // 이미 정산된 판매의 반품만 있는 날: −20,000 + 2,000 = −18,000
        val old = sale(1, 60_000, settleable = D.minusDays(5))
        val negative = calculate(listOf(refund(old, 20_000)))
        negative.payoutAmount shouldBe 0
        negative.carryOverOut shouldBe 18_000

        // 다음 정산: 판매자 몫 27,000 − 2,700 = 24,300에서 이월 18,000을 뺀다
        val next = calculate(listOf(sale(2, 27_000)), carryOverIn = 18_000)
        next.payoutAmount shouldBe 6_300
        next.carryOverOut shouldBe 0

        // 이월이 판매자 몫보다 크면 남은 만큼 다시 넘긴다
        val stillShort = calculate(listOf(sale(3, 10_000)), carryOverIn = 18_000) // 9,000 − 18,000
        stillShort.payoutAmount shouldBe 0
        stillShort.carryOverOut shouldBe 9_000
    }

    test("정산 가능일이 없거나 정산일 이후거나, 다른 판매자·이미 정산된 원장은 묶지 않는다") {
        shouldThrow<IllegalStateException> { calculate(listOf(sale(1, 1_000, settleable = null))) }.message shouldContain "정산 가능일이 없는"
        shouldThrow<IllegalStateException> { calculate(listOf(sale(1, 1_000, settleable = D))) }.message shouldContain "뒤인 원장"
        shouldThrow<IllegalStateException> { calculate(listOf(sale(1, 1_000, sellerId = 2))) }.message shouldContain "다른 판매자"
        val settled = sale(1, 1_000).apply { assignSettlement(99) }
        shouldThrow<IllegalStateException> { calculate(listOf(settled)) }.message shouldContain "이미 정산된"
        shouldThrow<IllegalStateException> { calculate(emptyList()) }.message shouldContain "원장 항목 없는"
    }

    test("지급은 CALCULATED에서 한 번만 되고 PAID 뒤에는 바뀌지 않는다") {
        val s = calculate(listOf(sale(1, 1_000)))
        s.markPaid(NOW.plusDays(2))
        s.status shouldBe SettlementStatus.PAID
        s.paidAt shouldBe NOW.plusDays(2)
        shouldThrow<IllegalStateException> { s.markPaid(NOW.plusDays(3)) }
    }

    test("이월은 한 번만, 만든 정산이 아닌 정산에서만 소멸한다") {
        val carryOver = SellerCarryOver(SELLER, 18_000, originSettlementId = 10, createdAt = NOW)
        shouldThrow<IllegalStateException> { carryOver.consume(10) }
        carryOver.consume(11)
        carryOver.consumedSettlementId shouldBe 11
        shouldThrow<IllegalStateException> { carryOver.consume(12) }
        shouldThrow<IllegalStateException> { SellerCarryOver(SELLER, 0, originSettlementId = 10, createdAt = NOW) }
    }
})
