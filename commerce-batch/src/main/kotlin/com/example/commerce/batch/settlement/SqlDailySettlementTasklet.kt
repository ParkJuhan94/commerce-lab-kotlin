package com.example.commerce.batch.settlement

import com.example.commerce.settlement.domain.BusinessCalendar
import org.slf4j.LoggerFactory
import org.springframework.batch.core.scope.context.ChunkContext
import org.springframework.batch.core.step.StepContribution
import org.springframework.batch.core.step.tasklet.Tasklet
import org.springframework.batch.infrastructure.repeat.RepeatStatus
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 대조용 일 정산: chunk Job([DailySettlementJobConfig])이 판매자마다 도메인 [com.example.commerce.settlement.domain.Settlement.calculate]로
 * 하는 일을 SQL 네 문장으로 한 번에 한다. 결과(정산·원장 표시·이월)가 chunk Job과 행 단위로 같아야 한다(통합 테스트가 같은 장면으로 비교).
 *
 * 1. 정산 INSERT … SELECT: 아직 정산 안 된 원장을 판매자별 `GROUP BY`, 소멸 안 된 이월을 붙이고 `GREATEST`로 지급·넘길 이월을 가른다
 * 2. 원장 UPDATE … JOIN: 이번에 만든 정산 id를 원장에 표시
 * 3. 이월 UPDATE … JOIN: 받은 이월 소멸(4보다 먼저 - 이번에 만든 이월을 스스로 빼 가지 않게)
 * 4. 이월 INSERT … SELECT: 지급이 모자란 정산마다 새 이월
 *
 * 대가(chunk Job과 비교해 기록할 것)
 * - 금액 규칙이 SQL에 한 벌 더 생긴다. 도메인 불변식(지급액 ≥ 0, 지급과 이월 중 하나만, 금액 흐름 항등식)은 `GREATEST`로 맞춰 쓸 뿐
 *   검사하지 않는다 → 뒤의 대사 Step과 통합 테스트의 행 단위 비교가 지킨다
 * - Tasklet 하나 = 트랜잭션 하나라 판매자 전체가 한꺼번에 커밋되거나 롤백된다. 중간에 실패하면 처음부터 다시 하고(restart 지점 없음),
 *   그동안 원장 행을 오래 잡는다. MySQL 문서상 REPEATABLE READ의 INSERT … SELECT는 읽은 원장 행에 공유 next-key 락을 걸어,
 *   1과 2 사이에 릴레이가 정산 대상 범위에 원장을 끼워 넣지 못한다(대신 릴레이가 기다린다). 동시에 돌려 확인하지는 않았고, 어긋나면 대사 Step이 잡는다
 *
 * 재실행 멱등: 그날 정산이 이미 있는 판매자는 1에서 빼고, 2~4는 이번에 만든 정산(id > 실행 전 최대 id)만 건드린다.
 */
class SqlDailySettlementTasklet(
    private val jdbcTemplate: JdbcTemplate,
    private val settlementDate: LocalDate,
    private val payoutBusinessDays: Int,
    private val clock: Clock,
) : Tasklet {
    override fun execute(contribution: StepContribution, chunkContext: ChunkContext): RepeatStatus {
        val now = LocalDateTime.now(clock)
        val cutoff = settlementDate.minusDays(1)
        val payoutDate = BusinessCalendar.plusBusinessDays(settlementDate, payoutBusinessDays)
        val watermark = jdbcTemplate.queryForObject("select coalesce(max(id), 0) from settlement", Long::class.java)!!

        val settlements = jdbcTemplate.update(INSERT_SETTLEMENTS, settlementDate, payoutDate, now, cutoff, settlementDate)
        val entries = jdbcTemplate.update(MARK_LEDGER, settlementDate, watermark, cutoff)
        val consumed = jdbcTemplate.update(CONSUME_CARRY_OVERS, settlementDate, watermark)
        val created = jdbcTemplate.update(CREATE_CARRY_OVERS, now, settlementDate, watermark)

        contribution.incrementWriteCount(settlements.toLong())
        contribution.stepExecution.executionContext.run {
            putInt("settlementCount", settlements)
            putInt("ledgerEntryCount", entries)
            putInt("consumedCarryOverCount", consumed)
            putInt("createdCarryOverCount", created)
        }
        log.info("SQL 일 정산 {}: 정산 {}건, 원장 {}줄, 이월 소멸 {}건·생성 {}건", settlementDate, settlements, entries, consumed, created)
        return RepeatStatus.FINISHED
    }

    companion object {
        private val log = LoggerFactory.getLogger(SqlDailySettlementTasklet::class.java)

        // 순 금액(net) = 판매 + 환불 − 수수료 − 받은 이월. 양수면 지급, 음수면 넘길 이월(Settlement.calculate와 같은 규칙)
        private val INSERT_SETTLEMENTS = """
            insert into settlement (seller_id, settlement_date, sale_amount, refund_amount, commission_amount, entry_count,
                                    carry_over_in, payout_amount, carry_over_out, payout_date, calculated_at, status)
            select t.seller_id, ?, t.sale, t.refund, t.commission, t.cnt, t.carry_in,
                   greatest(t.sale + t.refund - t.commission - t.carry_in, 0),
                   greatest(t.carry_in + t.commission - t.sale - t.refund, 0),
                   ?, ?, 'CALCULATED'
            from (
                select e.seller_id,
                       sum(case when e.type = 'SALE' then e.amount else 0 end) sale,
                       sum(case when e.type = 'REFUND' then e.amount else 0 end) refund,
                       sum(e.commission_amount) commission,
                       count(*) cnt,
                       coalesce(max(c.open_amount), 0) carry_in
                from settlement_ledger_entry e
                left join (
                    select seller_id, sum(amount) open_amount from seller_carry_over
                    where consumed_settlement_id is null group by seller_id
                ) c on c.seller_id = e.seller_id
                where e.settleable_date <= ? and e.settlement_id is null
                  and not exists (select 1 from settlement s where s.seller_id = e.seller_id and s.settlement_date = ?)
                group by e.seller_id
            ) t
            order by t.seller_id
        """.trimIndent()

        // 원장에는 seller_id로 시작하는 인덱스가 없다. 그냥 JOIN이면 정산 1만 건 × 원장 100만 줄에서 74분이 지나도 끝나지 않았다
        // (정산을 바깥에 두고 정산마다 원장을 다시 훑은 것으로 추정, 실행 계획은 확인하지 않음). STRAIGHT_JOIN으로 원장을 한 번 읽고 정산은
        // 유니크 키로 찾게 고정하니 Step 전체가 120초에 끝났다
        private val MARK_LEDGER = """
            update settlement_ledger_entry e
            straight_join settlement s on s.seller_id = e.seller_id and s.settlement_date = ? and s.id > ?
            set e.settlement_id = s.id
            where e.settleable_date <= ? and e.settlement_id is null
        """.trimIndent()

        private val CONSUME_CARRY_OVERS = """
            update seller_carry_over c
            join settlement s on s.seller_id = c.seller_id and s.settlement_date = ? and s.id > ?
            set c.consumed_settlement_id = s.id
            where c.consumed_settlement_id is null
        """.trimIndent()

        private val CREATE_CARRY_OVERS = """
            insert into seller_carry_over (seller_id, amount, origin_settlement_id, created_at)
            select seller_id, carry_over_out, id, ? from settlement
            where settlement_date = ? and id > ? and carry_over_out > 0
            order by id
        """.trimIndent()
    }
}
