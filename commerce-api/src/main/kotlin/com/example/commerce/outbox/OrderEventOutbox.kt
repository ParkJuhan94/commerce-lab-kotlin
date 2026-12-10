package com.example.commerce.outbox

import com.example.commerce.order.domain.OrderEvent
import com.example.commerce.order.domain.OrderEventType
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper

/**
 * 주문 이벤트를 아웃박스 행으로 남긴다. 상태를 바꾼 트랜잭션 안에서만 부를 수 있다(MANDATORY):
 * 트랜잭션 밖에서 부르면 바로 예외라, "주문은 롤백됐는데 이벤트만 남음"이 코드 실수로도 생기지 않는다.
 */
@Component
class OrderEventOutbox(
    private val outboxEventRepository: OutboxEventRepository,
    private val jsonMapper: JsonMapper,
) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun append(event: OrderEvent) {
        outboxEventRepository.save(
            OutboxEvent(
                aggregateType = AGGREGATE_TYPE,
                aggregateId = event.orderId,
                eventType = OrderEventType.of(event).name,
                payload = jsonMapper.writeValueAsString(event),
                createdAt = event.occurredAt,
            ),
        )
    }

    fun read(outbox: OutboxEvent): OrderEvent {
        check(outbox.aggregateType == AGGREGATE_TYPE) { "주문 이벤트가 아니다: ${outbox.id} ${outbox.aggregateType}" }
        return jsonMapper.readValue(outbox.payload, OrderEventType.valueOf(outbox.eventType).eventClass)
    }

    companion object {
        const val AGGREGATE_TYPE = "ORDER"
    }
}
