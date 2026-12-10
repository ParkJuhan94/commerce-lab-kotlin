package com.example.commerce

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** 테스트가 날짜를 넘길 수 있는 시계. 결제·환불·구매확정이 서로 다른 날 일어나는 장면에 쓴다 */
class MutableClock(private var now: Instant, private val zone: ZoneId) : Clock() {
    override fun getZone(): ZoneId = zone

    override fun withZone(zone: ZoneId): Clock = MutableClock(now, zone)

    override fun instant(): Instant = now

    fun set(dateTime: LocalDateTime) {
        now = dateTime.atZone(zone).toInstant()
    }
}

@TestConfiguration(proxyBeanMethods = false)
class MutableClockConfig {
    @Bean
    @Primary
    fun mutableClock(): MutableClock {
        val zone = ZoneId.of("Asia/Seoul")
        return MutableClock(LocalDateTime.of(2026, 12, 1, 10, 0).atZone(zone).toInstant(), zone)
    }
}
