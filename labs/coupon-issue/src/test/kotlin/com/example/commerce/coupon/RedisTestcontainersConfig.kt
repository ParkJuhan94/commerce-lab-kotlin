package com.example.commerce.coupon

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.containers.GenericContainer

/**
 * 분산락(B)용 Redis 컨테이너. Redisson 스타터가 시작 시 Redis에 접속하므로 @SpringBootTest 전부에 필요하다.
 * @ServiceConnection(name = "redis")가 DataRedisConnectionDetails를 만들고, Redisson 자동 구성이 그것을 읽는다.
 */
@TestConfiguration(proxyBeanMethods = false)
class RedisTestcontainersConfig {
    @Bean
    @ServiceConnection(name = "redis")
    fun redis(): GenericContainer<*> = GenericContainer("redis:7.4-alpine").withExposedPorts(6379)
}
