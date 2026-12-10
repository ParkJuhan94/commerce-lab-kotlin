package com.example.commerce.outbox

import com.example.commerce.settlement.application.SettlementLedgerRecorder
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Limit
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.LocalDateTime
import javax.sql.DataSource

/**
 * 폴링 릴레이: 처리 안 한 아웃박스 행을 id 순서로 읽어 정산 원장에 쓴다(브로커 없음).
 *
 * - 순서: 같은 항목의 판매가 환불·확정보다 먼저 쌓여야 해서 한 번에 하나만 돈다. 앱이 여럿이어도 MySQL 이름 락
 *   (`GET_LOCK`)을 잡은 쪽만 처리하고 나머지는 이번 주기를 건너뛴다
 * - 트랜잭션: 행 하나 = 트랜잭션 하나(원장 쓰기 + 처리 표시). 둘이 같은 DB라 함께 커밋되거나 함께 롤백된다
 * - 실패: 그 행에서 멈추고(실패 횟수·마지막 오류를 남김) 다음 주기에 같은 행부터 다시 한다. 건너뛰면 뒤의 환불이 판매 없이 오거나
 *   순서가 뒤바뀐다. 대가로 한 행이 계속 실패하면 뒤가 전부 밀린다 → `fail_count`·경고 로그로 드러낸다
 */
@Component
class OutboxRelay(
    private val outboxEventRepository: OutboxEventRepository,
    private val orderEventOutbox: OrderEventOutbox,
    private val ledgerRecorder: SettlementLedgerRecorder,
    private val transactionTemplate: TransactionTemplate,
    private val dataSource: DataSource,
    private val clock: Clock,
) {
    /** 처리할 행이 없어지거나 실패할 때까지 [BATCH_SIZE]씩 읽어 처리한다 */
    fun relayOnce(): RelayResult {
        // 이름 락은 잡은 커넥션(세션)에 묶이므로, 처리하는 동안 이 커넥션을 따로 쥐고 있다가 같은 커넥션으로 푼다
        dataSource.connection.use { lockConnection ->
            if (!tryLock(lockConnection)) return RelayResult(lockAcquired = false, processed = 0, failedEventId = null)
            try {
                return drain()
            } finally {
                release(lockConnection)
            }
        }
    }

    private fun drain(): RelayResult {
        var processed = 0
        while (true) {
            val ids = outboxEventRepository.findUnprocessedIds(Limit.of(BATCH_SIZE))
            if (ids.isEmpty()) return RelayResult(lockAcquired = true, processed = processed, failedEventId = null)
            for (id in ids) {
                try {
                    transactionTemplate.executeWithoutResult { process(id) }
                    processed++
                } catch (e: Exception) {
                    transactionTemplate.executeWithoutResult { outboxEventRepository.findById(id).get().recordFailure(e) }
                    log.warn("아웃박스 {} 처리 실패, 이 행에서 멈춘다(다음 주기에 다시)", id, e)
                    return RelayResult(lockAcquired = true, processed = processed, failedEventId = id)
                }
            }
        }
    }

    private fun process(id: Long) {
        val outbox = outboxEventRepository.findById(id).get()
        if (outbox.isProcessed) return
        ledgerRecorder.record(id, orderEventOutbox.read(outbox))
        outbox.markProcessed(LocalDateTime.now(clock))
    }

    private fun tryLock(connection: java.sql.Connection): Boolean =
        connection.prepareStatement("SELECT GET_LOCK(?, 0)").use { statement ->
            statement.setString(1, LOCK_NAME)
            statement.executeQuery().use { it.next() && it.getInt(1) == 1 }
        }

    private fun release(connection: java.sql.Connection) {
        connection.prepareStatement("SELECT RELEASE_LOCK(?)").use { statement ->
            statement.setString(1, LOCK_NAME)
            statement.executeQuery().close()
        }
    }

    /** 한 번 돈 결과. [failedEventId]가 있으면 그 행에서 멈췄다 */
    data class RelayResult(val lockAcquired: Boolean, val processed: Int, val failedEventId: Long?)

    companion object {
        const val LOCK_NAME = "commerce.outbox-relay"
        private const val BATCH_SIZE = 100
        private val log = LoggerFactory.getLogger(OutboxRelay::class.java)
    }
}
