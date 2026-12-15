package com.example.commerce.batch.settlement

import org.springframework.batch.core.partition.Partitioner
import org.springframework.batch.infrastructure.item.ExecutionContext
import org.springframework.jdbc.core.JdbcTemplate
import java.time.LocalDate

/** 판매자 범위를 어떻게 나눌지. 파티션 Job의 `partitioner` 파라미터 값 */
enum class SellerPartitionMethod {
    /** 정산 대상 판매자 id의 min~max를 같은 너비로. 판매자가 고르게 퍼져 있으면 충분하지만, 큰 판매자가 한 범위에 몰리면 그 파티션이 전체 시간을 정한다 */
    ID_RANGE,

    /** 판매자별 정산 대상 원장 수를 세어 누적 건수가 비슷해지도록 경계를 정한다. 대가로 나누기 전에 GROUP BY 한 번을 더 돈다 */
    LEDGER_COUNT,
}

/**
 * 파티션 Job의 Partitioner. 각 파티션 ExecutionContext에 `minSellerId`·`maxSellerId`(양 끝 포함)를 넣고,
 * 워커 Step의 Reader가 그 범위의 정산 대상 판매자만 읽는다. 대상이 없으면 파티션도 없다.
 *
 * [gridSize]는 Step 빌더의 값 대신 Job 파라미터로 받는다(실행마다 파티션 수를 바꿔 재려고).
 */
class SellerRangePartitioner(
    private val jdbcTemplate: JdbcTemplate,
    private val settlementDate: LocalDate,
    private val method: SellerPartitionMethod,
    private val gridSize: Int,
) : Partitioner {
    init {
        require(gridSize >= 1) { "파티션 수는 1 이상이어야 한다: $gridSize" }
    }

    override fun partition(ignored: Int): Map<String, ExecutionContext> {
        val cutoff = settlementDate.minusDays(1)
        val ranges = when (method) {
            SellerPartitionMethod.ID_RANGE -> byIdRange(cutoff)
            SellerPartitionMethod.LEDGER_COUNT -> byLedgerCount(cutoff)
        }
        return ranges.withIndex().associate { (i, range) ->
            "partition$i" to ExecutionContext().apply {
                putLong(MIN_SELLER_ID, range.first)
                putLong(MAX_SELLER_ID, range.last)
            }
        }
    }

    private fun byIdRange(cutoff: LocalDate): List<LongRange> {
        val (min, max) = jdbcTemplate.queryForObject(
            "select min(seller_id), max(seller_id) from settlement_ledger_entry where settleable_date <= ? and settlement_id is null",
            { rs, _ -> rs.getLong(1).takeUnless { rs.wasNull() } to rs.getLong(2).takeUnless { rs.wasNull() } },
            cutoff,
        )
        if (min == null || max == null) return emptyList()
        val width = (max - min + 1 + gridSize - 1) / gridSize // 올림: 마지막 범위가 max를 넘지 않게 아래에서 자른다
        return (0 until gridSize).map { min + it * width }.filter { it <= max }.map { it..minOf(it + width - 1, max) }
    }

    /** 판매자 id 순으로 누적 건수가 전체의 k/gridSize를 넘는 판매자에서 끊는다. 한 판매자는 쪼개지 않으므로 큰 판매자 하나보다 고르게는 못 나눈다 */
    private fun byLedgerCount(cutoff: LocalDate): List<LongRange> {
        val counts = jdbcTemplate.query(
            """
            select seller_id, count(*) from settlement_ledger_entry
            where settleable_date <= ? and settlement_id is null
            group by seller_id order by seller_id
            """.trimIndent(),
            { rs, _ -> rs.getLong(1) to rs.getLong(2) },
            cutoff,
        )
        if (counts.isEmpty()) return emptyList()
        val total = counts.sumOf { it.second }
        val ranges = mutableListOf<LongRange>()
        var start = counts.first().first
        var cumulative = 0L
        for (i in counts.indices) {
            val (sellerId, count) = counts[i]
            cumulative += count
            val isLast = i == counts.lastIndex
            if (isLast || (ranges.size < gridSize - 1 && cumulative >= total * (ranges.size + 1) / gridSize)) {
                ranges += start..sellerId
                if (!isLast) start = counts[i + 1].first
            }
        }
        return ranges
    }

    companion object {
        const val MIN_SELLER_ID = "minSellerId"
        const val MAX_SELLER_ID = "maxSellerId"
    }
}
