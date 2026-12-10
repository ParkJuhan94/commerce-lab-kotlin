package com.example.commerce.coupon.measure

import com.example.commerce.coupon.issue.CouponIssueWriter
import org.redisson.api.RLock
import org.redisson.api.RedissonClient
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultScriptExecutor
import org.springframework.data.redis.core.script.ScriptExecutor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 요청 하나 안의 구간별 소요 시간을 모은다. 1,000건 수준이라 값을 전부 모아 분위수를 낸다.
 * 운영 코드는 건드리지 않고, 발급 방식이 받는 협력 객체를 아래 래퍼로 바꿔 끼워 잰다.
 */
class SegmentTimer {
    private val samples = ConcurrentHashMap<String, ConcurrentLinkedQueue<Long>>()

    /** B의 락 보유 구간(tryLock이 돌아온 순간 ~ unlock이 돌아온 순간). 락 넘겨받는 틈을 계산하려고 시각을 남긴다 */
    val lockHolds = ConcurrentLinkedQueue<LongRange>()

    fun record(segment: String, nanos: Long) {
        samples.computeIfAbsent(segment) { ConcurrentLinkedQueue() }.add(nanos)
    }

    inline fun <T> time(segment: String, block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            record(segment, System.nanoTime() - start)
        }
    }

    fun sumMillis(segment: String): Double = (samples[segment]?.sum() ?: 0L) / 1e6

    fun report(): String = samples.toSortedMap().entries.joinToString("\n") { (segment, values) ->
        val sorted = values.sorted()
        fun pct(p: Double) = sorted[((sorted.size - 1) * p).toInt()] / 1e6
        "  %-26s n=%4d  합 %8.1fms  p50 %6.2f  p95 %6.2f  max %7.2f".format(
            segment, sorted.size, sorted.sum() / 1e6, pct(0.5), pct(0.95), sorted.last() / 1e6,
        )
    }
}

/** 트랜잭션 구간. 결과 갈래(Issued·SoldOut 등)별로 나눠 센다: 발급과 매진은 쿼리 수가 다르다 */
class TimedTransactionTemplate(
    transactionManager: PlatformTransactionManager,
    private val timer: SegmentTimer,
) : TransactionTemplate(transactionManager) {
    override fun <T : Any?> execute(action: TransactionCallback<T>): T {
        val start = System.nanoTime()
        val result = super.execute(action)
        timer.record("tx:${result?.let { it::class.simpleName }}", System.nanoTime() - start)
        return result
    }
}

/**
 * C의 Lua 스크립트 왕복. RedisTemplate.execute(script, ...)는 Kotlin에서 override할 수 없는 제네릭 시그니처라
 * (JSpecify 경계가 메서드와 RedisScript에서 달라 맞출 수 없다) 템플릿이 위임하는 ScriptExecutor를 프록시로 감싼다.
 */
@Suppress("UNCHECKED_CAST")
fun timedStringRedisTemplate(connectionFactory: RedisConnectionFactory, timer: SegmentTimer): StringRedisTemplate =
    StringRedisTemplate(connectionFactory).apply {
        val delegate: ScriptExecutor<*> = DefaultScriptExecutor(this)
        setScriptExecutor(proxy(delegate) { method, _, call -> if (method == "execute") timer.time("redis:lua") { call() } else call() } as ScriptExecutor<String>)
    }

/** C의 DB 저장(Redis가 통과시킨 발급 요청만 들어온다) */
fun CouponIssueWriter.timed(timer: SegmentTimer) = CouponIssueWriter { couponId, userId ->
    timer.time("db:write") { write(couponId, userId) }
}

/** B의 락 연산. RedissonClient·RLock은 인터페이스라 JDK 프록시로 getLock이 돌려주는 락만 감싼다 */
fun RedissonClient.timed(timer: SegmentTimer): RedissonClient =
    proxy(this) { method, args, call ->
        val result = call()
        if (method == "getLock") (result as RLock).timed(timer) else result
    }

private fun RLock.timed(timer: SegmentTimer): RLock {
    val acquiredAt = ThreadLocal<Long>()
    return proxy(this) { method, _, call ->
        when (method) {
            "tryLock" -> timer.time("lock:tryLock") { call() }.also { if (it == true) acquiredAt.set(System.nanoTime()) }
            "isHeldByCurrentThread" -> timer.time("lock:isHeldByCurrentThread") { call() }
            "unlock" -> timer.time("lock:unlock") { call() }.also {
                timer.lockHolds.add(acquiredAt.get()..System.nanoTime())
            }
            else -> call()
        }
    }
}

internal inline fun <reified T : Any> proxy(target: T, crossinline handler: (method: String, args: Array<Any?>, call: () -> Any?) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, rawArgs ->
        val args = rawArgs ?: emptyArray()
        handler(method.name, args) {
            try {
                method.invoke(target, *args)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    } as T
