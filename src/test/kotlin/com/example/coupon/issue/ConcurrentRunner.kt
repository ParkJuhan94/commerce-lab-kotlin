package com.example.coupon.issue

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 요청 결과 집계. 예외는 클래스 이름으로 센다(데드락·락 타임아웃 등을 구분해 보려고). */
data class ConcurrentRunResult(
    val outcomes: Map<String, Int>,
    val elapsedMillis: Long,
    /** 예외 종류별 첫 번째 근본 원인 메시지(데드락인지 타임아웃인지 구분용) */
    val errorSamples: Map<String, String> = emptyMap(),
) {
    fun count(result: IssueResult): Int = outcomes[result.name] ?: 0
}

/**
 * requests개의 작업을 threads개 스레드로 "동시에 출발"시킨다. 모든 작업이 준비될 때까지 startGate에서 기다렸다가
 * 한 번에 풀어, 스레드 생성 시간 차이로 요청이 순차 실행처럼 흩어지는 것을 줄인다.
 */
fun runConcurrently(requests: Int, threads: Int = 32, task: (index: Int) -> IssueResult): ConcurrentRunResult {
    val pool = Executors.newFixedThreadPool(threads)
    val ready = CountDownLatch(threads)
    val startGate = CountDownLatch(1)
    val done = CountDownLatch(requests)
    val outcomes = ConcurrentHashMap<String, AtomicInteger>()
    val errorSamples = ConcurrentHashMap<String, String>()
    val nextIndex = AtomicInteger(0)

    repeat(threads) {
        pool.submit {
            ready.countDown()
            startGate.await()
            while (true) {
                val index = nextIndex.getAndIncrement()
                if (index >= requests) break
                val key = try {
                    task(index).name
                } catch (e: Exception) {
                    "ERROR:${e.javaClass.simpleName}".also { key ->
                        errorSamples.putIfAbsent(key, rootCauseOf(e).let { "${it.javaClass.simpleName}: ${it.message}" })
                    }
                }
                outcomes.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
                done.countDown()
            }
        }
    }

    ready.await()
    val startedAt = System.nanoTime()
    startGate.countDown()
    check(done.await(2, TimeUnit.MINUTES)) { "동시 요청이 2분 안에 끝나지 않았다" }
    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
    pool.shutdown()

    return ConcurrentRunResult(outcomes.mapValues { it.value.get() }.toSortedMap(), elapsed, errorSamples.toMap())
}

private fun rootCauseOf(e: Throwable): Throwable = generateSequence(e) { it.cause }.last()
