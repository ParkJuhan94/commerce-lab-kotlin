package com.example.commerce.order.domain

/**
 * 주문 금액 계산 중 쿠폰과 무관한 순수 계산.
 */
object OrderPricing {
    /**
     * [total]을 [weights]에 비례해 나눈다(장바구니 쿠폰 안분).
     * - 각 몫은 원 미만을 버리고, 남은 원은 가중치(항목 금액)가 가장 큰 항목에 준다. 같으면 앞 항목이다
     * - 남은 원을 받는 항목의 몫이 그 항목 금액을 넘으면 넘는 만큼을 다음으로 큰 항목에 준다.
     *   예: 1원짜리 세 항목에 2원 할인이면 비례 몫은 모두 0원, 남은 2원을 한 항목이 다 받을 수 없다
     * - 결과: 몫의 합 = [total], 각 몫 ≤ 그 항목의 가중치. 같은 입력이면 항상 같은 결과다
     */
    fun allocate(total: Long, weights: List<Long>): List<Long> {
        require(weights.isNotEmpty()) { "나눌 항목이 없다" }
        require(weights.all { it >= 0 }) { "가중치는 0 이상이어야 한다: $weights" }
        val sum = weights.sum()
        require(total in 0..sum) { "나눌 금액은 0 이상 가중치 합($sum) 이하여야 한다: $total" }
        if (total == 0L) return weights.map { 0L }

        val shares = weights.map { Math.multiplyExact(it, total) / sum }.toLongArray()
        var remainder = total - shares.sum()
        val byWeightDesc = weights.indices.sortedWith(compareByDescending<Int> { weights[it] }.thenBy { it })
        for (i in byWeightDesc) {
            if (remainder == 0L) break
            val give = minOf(remainder, weights[i] - shares[i])
            shares[i] += give
            remainder -= give
        }
        check(remainder == 0L) { "남은 원을 나누지 못했다: $remainder" }
        return shares.toList()
    }

    /** 누적 비례 금액: [amount] × [part] / [whole], 원 미만 버림. part = whole이면 정확히 [amount]다 */
    fun proportion(amount: Long, part: Int, whole: Int): Long = Math.multiplyExact(amount, part.toLong()) / whole
}
