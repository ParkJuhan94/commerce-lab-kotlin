package com.example.commerce.outbox

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.time.LocalDateTime

/**
 * 트랜잭셔널 아웃박스 행. 상태를 바꾼 트랜잭션 안에서 함께 저장해, "상태는 바뀌었는데 이벤트는 사라짐"과
 * "이벤트는 나갔는데 상태는 롤백됨"이 생기지 않게 한다. 폴링 릴레이가 [id] 순서로 읽어 처리하고 [processedAt]을 채운다.
 * 처리한 행은 지우지 않는다(어떤 이벤트로 원장이 쌓였는지 거꾸로 따라갈 수 있게).
 */
@Entity
@Table(
    name = "outbox_event",
    // 릴레이 조회(processed_at is null order by id)가 이 인덱스만 타게 한다
    indexes = [Index(name = "idx_outbox_unprocessed", columnList = "processed_at, id")],
)
class OutboxEvent(
    @Column(name = "aggregate_type", nullable = false, length = 30)
    val aggregateType: String,

    @Column(name = "aggregate_id", nullable = false)
    val aggregateId: Long,

    @Column(name = "event_type", nullable = false, length = 40)
    val eventType: String,

    @Column(nullable = false, columnDefinition = "json")
    val payload: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: LocalDateTime,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    @Column(name = "processed_at")
    var processedAt: LocalDateTime? = null
        protected set

    /** 처리에 실패한 횟수. 릴레이는 실패한 행에서 멈추고 다음 주기에 같은 행부터 다시 한다 */
    @Column(name = "fail_count", nullable = false)
    var failCount: Int = 0
        protected set

    @Column(name = "last_error", length = 500)
    var lastError: String? = null
        protected set

    val isProcessed: Boolean get() = processedAt != null

    fun markProcessed(now: LocalDateTime) {
        check(processedAt == null) { "이미 처리한 아웃박스 행이다: $id" }
        processedAt = now
    }

    fun recordFailure(error: Throwable) {
        failCount += 1
        lastError = "${error.javaClass.simpleName}: ${error.message}".take(500)
    }
}

interface OutboxEventRepository : JpaRepository<OutboxEvent, Long> {
    @Query("select e.id from OutboxEvent e where e.processedAt is null order by e.id")
    fun findUnprocessedIds(limit: Limit): List<Long>
}
