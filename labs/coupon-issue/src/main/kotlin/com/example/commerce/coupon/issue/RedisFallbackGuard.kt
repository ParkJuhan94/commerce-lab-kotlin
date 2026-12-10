package com.example.commerce.coupon.issue

import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import org.redisson.client.RedisException
import org.redisson.spring.starter.RedissonAutoConfigurationCustomizer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * B·C가 Redis를 쓸 수 없을 때 빨리 실패하고 DB 방식(A2 조건부 UPDATE)으로 발급한다.
 * - Redis 호출만 서킷 브레이커로 감싼다. DB 실패는 실패율에 섞지 않는다
 * - 서킷이 열려 있거나 Redis 호출이 실패하면 [fallbackIssuer]로 발급한다. 정합성은 DB의 조건부 UPDATE와 유니크 제약이 지킨다
 * - 우회는 DB 쓰기가 조건부 UPDATE인 방식끼리만 섞을 수 있다. 읽은 값 + 1을 쓰는 방식(A0, 예전 B)과 섞이면 서로의 증가분을 덮어쓴다
 *
 * 우회하는 동안 매진 뒤 요청까지 모두 DB로 내려간다(C가 DB 앞에서 거르던 몫). 장애가 풀리면 C의 Redis 발급 기록은
 * 우회 중 발급만큼 DB보다 뒤처지는데, 이것은 C가 "DB는 매진·이미 발급이라는데 Redis는 통과시켰다"를 만났을 때
 * 다시 채우는 경로가 맡는다(유실 장애와 같은 경로).
 */
@Component
class RedisFallbackGuard(
    private val redisCircuitBreaker: CircuitBreaker,
    private val fallbackIssuer: ConditionalUpdateCouponIssuer,
) {
    /**
     * [redisCall]이 성공하면 그 결과로 [onSuccess]를 실행하고, Redis를 쓸 수 없으면 DB 방식으로 발급한다.
     * [onSuccess] 안의 Redis 호출(락 해제, 보상 등)은 감싸지 않는다. 그 시점에는 이미 Redis 결과에 따라 일을 시작했다.
     */
    fun <T> issueOrFallback(couponId: Long, userId: Long, redisCall: () -> T, onSuccess: (T) -> IssueResult): IssueResult {
        val value = try {
            redisCircuitBreaker.executeSupplier { redisCall() }
        } catch (e: CallNotPermittedException) {
            // 서킷이 열려 있다. 요청마다 로그를 남기지 않는다(상태 전이는 서킷 이벤트 로그가 남긴다)
            return fallbackIssuer.issue(couponId, userId)
        } catch (e: Exception) {
            if (!isRedisFailure(e)) throw e
            log.warn("Redis 호출 실패, DB 방식으로 발급한다: coupon={}, {}", couponId, e.toString())
            return fallbackIssuer.issue(couponId, userId)
        }
        return onSuccess(value)
    }

    /** Redis 호출은 성공했지만 그 결과로 Redis 경로를 쓸 수 없을 때(B의 락 대기 시간 초과) DB 방식으로 발급한다. 서킷 실패로 세지 않는다 */
    fun fallback(couponId: Long, userId: Long): IssueResult = fallbackIssuer.issue(couponId, userId)

    companion object {
        private val log = LoggerFactory.getLogger(RedisFallbackGuard::class.java)

        /** Redisson을 직접 쓰면(B) RedisException, Spring Data Redis를 거치면(C) DataAccessException으로 바뀌어 온다 */
        fun isRedisFailure(e: Throwable): Boolean = e is RedisException || e is DataAccessException
    }
}

/**
 * Redis 다운 때 요청이 기다리는 시간을 줄인다. 기본값(응답 타임아웃 3초, 재시도 4회, 재시도 간격 1~2초)으로는
 * 요청 하나가 3~21초를 붙잡혔다(vault "Redis 장애와 C 재구성").
 * - 응답 타임아웃·연결 타임아웃은 `spring.data.redis.timeout`·`connect-timeout`을 Redisson 스타터가 그대로 읽는다
 * - 재시도는 끈다. 실패하면 DB 방식으로 우회하므로 Redis를 다시 기다려 얻는 것이 없다
 */
@Configuration(proxyBeanMethods = false)
class RedisFailFastConfig {
    @Bean
    fun redissonRetryCustomizer(@Value("\${coupon.redis.retry-attempts}") retryAttempts: Int) =
        RedissonAutoConfigurationCustomizer { config ->
            config.useSingleServer().setRetryAttempts(retryAttempts)
        }

    /**
     * Redis 하나에 서킷 하나. B·C가 같은 Redis를 쓰므로 함께 열리고 닫힌다.
     * - 최근 20건 중 10건 이상 실패하면 연다(호출이 10건 모이기 전에는 열지 않는다)
     * - 연 뒤 5초 동안은 Redis를 부르지 않고, 그 뒤 들어온 요청 3건으로 회복을 확인한다
     */
    @Bean
    fun redisCircuitBreaker(): CircuitBreaker =
        CircuitBreaker.of(
            "redis",
            CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(20)
                .minimumNumberOfCalls(10)
                .failureRateThreshold(50f)
                .waitDurationInOpenState(Duration.ofSeconds(5))
                .permittedNumberOfCallsInHalfOpenState(3)
                .build(),
        ).apply {
            eventPublisher.onStateTransition { log.warn("Redis 서킷 상태 전이: {}", it.stateTransition) }
        }

    companion object {
        private val log = LoggerFactory.getLogger(RedisFailFastConfig::class.java)
    }
}
