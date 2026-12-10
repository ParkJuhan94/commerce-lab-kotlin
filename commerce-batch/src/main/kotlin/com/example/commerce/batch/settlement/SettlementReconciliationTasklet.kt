package com.example.commerce.batch.settlement

import org.slf4j.LoggerFactory
import org.springframework.batch.core.step.StepContribution
import org.springframework.batch.core.scope.context.ChunkContext
import org.springframework.batch.core.step.tasklet.Tasklet
import org.springframework.batch.infrastructure.repeat.RepeatStatus
import org.springframework.jdbc.core.JdbcTemplate
import java.time.LocalDate

/**
 * 대사 Step: 정산 루트는 합계만 갖고 원장은 `settlement_id`로 가리켜서, "정산 합계 = 묶인 원장 합계"를 애그리거트 밖에서 확인한다.
 * 그날 정산마다 원장 판매·환불·수수료·건수, 받은 이월 = 소멸 처리한 이월 합, 넘길 이월 = 새로 만든 이월을 SQL로 다시 더해 맞춰 본다.
 *
 * 하나라도 어긋나면 어긋난 판매자와 차이를 로그와 Step ExecutionContext(`mismatches`)에 남기고 Step을 실패시킨다(사용자 선택).
 * 저장된 정산은 그대로 두고, 원인을 고친 뒤 같은 파라미터로 restart하면 이 Step만 다시 돈다.
 */
class SettlementReconciliationTasklet(
    private val jdbcTemplate: JdbcTemplate,
    private val settlementDate: LocalDate,
) : Tasklet {
    override fun execute(contribution: StepContribution, chunkContext: ChunkContext): RepeatStatus {
        val rows = jdbcTemplate.query(SQL, { rs, _ ->
            Row(
                settlementId = rs.getLong("id"),
                sellerId = rs.getLong("seller_id"),
                expected = listOf(rs.getLong("sale_amount"), rs.getLong("refund_amount"), rs.getLong("commission_amount"), rs.getLong("entry_count"), rs.getLong("carry_over_in"), rs.getLong("carry_over_out")),
                actual = listOf(rs.getLong("l_sale"), rs.getLong("l_refund"), rs.getLong("l_commission"), rs.getLong("l_count"), rs.getLong("c_in"), rs.getLong("c_out")),
            )
        }, settlementDate, settlementDate)

        val mismatches = rows.filter { it.expected != it.actual }.map { row ->
            val diffs = FIELDS.indices.filter { row.expected[it] != row.actual[it] }
                .joinToString(", ") { "${FIELDS[it]} 정산 ${row.expected[it]} / 원장 ${row.actual[it]}" }
            "정산 ${row.settlementId} 판매자 ${row.sellerId}: $diffs"
        }
        val context = contribution.stepExecution.executionContext
        context.putInt("settlementCount", rows.size)
        context.putInt("mismatchCount", mismatches.size)
        if (mismatches.isNotEmpty()) {
            context.putString("mismatches", mismatches.take(MAX_RECORDED).joinToString("\n"))
            mismatches.forEach { log.error("정산 대사 불일치 {}: {}", settlementDate, it) }
            throw SettlementReconciliationException("$settlementDate 정산 ${rows.size}건 중 ${mismatches.size}건이 원장과 다르다")
        }
        log.info("정산 대사 {}: 정산 {}건 모두 원장과 일치", settlementDate, rows.size)
        return RepeatStatus.FINISHED
    }

    private data class Row(val settlementId: Long, val sellerId: Long, val expected: List<Long>, val actual: List<Long>)

    companion object {
        private val log = LoggerFactory.getLogger(SettlementReconciliationTasklet::class.java)
        private const val MAX_RECORDED = 100
        private val FIELDS = listOf("판매", "환불", "수수료", "건수", "받은 이월", "넘길 이월")

        private val SQL = """
            select s.id, s.seller_id, s.sale_amount, s.refund_amount, s.commission_amount, s.entry_count, s.carry_over_in, s.carry_over_out,
                   coalesce(l.sale, 0) l_sale, coalesce(l.refund, 0) l_refund, coalesce(l.commission, 0) l_commission, coalesce(l.cnt, 0) l_count,
                   (select coalesce(sum(c.amount), 0) from seller_carry_over c where c.consumed_settlement_id = s.id) c_in,
                   (select coalesce(sum(c.amount), 0) from seller_carry_over c where c.origin_settlement_id = s.id) c_out
            from settlement s
            left join (
                select e.settlement_id,
                       sum(case when e.type = 'SALE' then e.amount else 0 end) sale,
                       sum(case when e.type = 'REFUND' then e.amount else 0 end) refund,
                       sum(e.commission_amount) commission,
                       count(*) cnt
                from settlement_ledger_entry e
                join settlement s2 on s2.id = e.settlement_id and s2.settlement_date = ?
                group by e.settlement_id
            ) l on l.settlement_id = s.id
            where s.settlement_date = ?
            order by s.id
        """.trimIndent()
    }
}

class SettlementReconciliationException(message: String) : RuntimeException(message)
