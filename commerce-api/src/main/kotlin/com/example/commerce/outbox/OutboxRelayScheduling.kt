package com.example.commerce.outbox

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled

/**
 * 릴레이를 주기적으로 돌린다. 테스트는 `commerce.outbox.relay.enabled=false`로 끄고 [OutboxRelay.relayOnce]를 직접 부른다
 * (스케줄러가 뒤에서 같이 돌면 원장이 언제 쌓였는지 테스트가 정할 수 없다).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = ["commerce.outbox.relay.enabled"], havingValue = "true", matchIfMissing = true)
class OutboxRelayScheduling(private val relay: OutboxRelay) {
    @Scheduled(fixedDelayString = "\${commerce.outbox.relay.fixed-delay:1s}")
    fun relay() {
        relay.relayOnce()
    }
}
