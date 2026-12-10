package com.example.commerce.coupon.issue

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.minutes

/** 결과 집계 키. Issued는 발급 ID가 요청마다 달라 값이 아니라 갈래(클래스) 이름으로 센다 */
fun outcomeKey(type: KClass<out IssueResult>): String = type.simpleName!!

/** 요청 결과 집계. 결과는 갈래 이름(`outcomeKey`), 예외는 클래스 이름으로 센다(데드락·락 타임아웃 등을 구분해 보려고). */
data class ConcurrentRunResult(
    val outcomes: Map<String, Int>,
    val elapsedMillis: Long,
    /** 예외 종류별 첫 번째 근본 원인 메시지(데드락인지 타임아웃인지 구분용) */
    val errorSamples: Map<String, String> = emptyMap(),
    /** 발급 호출(task)이 같은 순간에 가장 많이 실행 중이던 수. "1,000명 동시"가 실제로 몇 개 동시였는지 */
    val maxInFlight: Int = 0,
) {
    fun count(type: KClass<out IssueResult>): Int = outcomes[outcomeKey(type)] ?: 0
}

/** 정합성 테스트가 동시 요청을 보내는 방법. 같은 시나리오를 두 러너로 각각 돌려 결과와 실제 동시 실행 수를 비교한다. */
enum class RequestRunner {
    /** 고정 스레드풀(최대 32). 비교표 처리 시간의 기준 */
    THREADS {
        override suspend fun run(requests: Int, task: (index: Int) -> IssueResult) =
            runConcurrently(requests, threads = minOf(DEFAULT_THREADS, requests), task = task)
    },

    /** 요청마다 코루틴 하나(`launch(Dispatchers.IO)`). 동시 실행 수는 Dispatchers.IO의 병렬도가 정한다 */
    COROUTINES {
        override suspend fun run(requests: Int, task: (index: Int) -> IssueResult) = runWithCoroutines(requests, task = task)
    },
    ;

    abstract suspend fun run(requests: Int, task: (index: Int) -> IssueResult): ConcurrentRunResult
}

private const val DEFAULT_THREADS = 32

/**
 * requests개의 작업을 threads개 스레드로 "동시에 출발"시킨다. 모든 작업이 준비될 때까지 startGate에서 기다렸다가
 * 한 번에 풀어, 스레드 생성 시간 차이로 요청이 순차 실행처럼 흩어지는 것을 줄인다.
 */
fun runConcurrently(requests: Int, threads: Int = DEFAULT_THREADS, task: (index: Int) -> IssueResult): ConcurrentRunResult {
    val pool = Executors.newFixedThreadPool(threads)
    val ready = CountDownLatch(threads)
    val startGate = CountDownLatch(1)
    val done = CountDownLatch(requests)
    val recorder = OutcomeRecorder()
    val nextIndex = AtomicInteger(0)

    repeat(threads) {
        pool.submit {
            ready.countDown()
            startGate.await()
            while (true) {
                val index = nextIndex.getAndIncrement()
                if (index >= requests) break
                recorder.record { task(index) }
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

    return recorder.result(elapsed)
}

/**
 * requests개의 작업을 코루틴 하나씩(`coroutineScope` + `launch(dispatcher)`)으로 띄운다. 모든 코루틴이 출발선에 모인 뒤 한 번에 푼다.
 * 출발선에서 기다리는 동안에는 suspend 상태라 스레드를 쥐지 않지만, 풀린 뒤의 발급 호출은 블로킹(JDBC)이라
 * 같은 순간에 도는 수는 디스패처의 스레드 수를 넘지 못한다(Dispatchers.IO 기본 64).
 * withTimeout은 suspend 지점에서만 취소되므로, 블로킹 호출이 멈춘 경우까지 끊지는 못한다.
 */
suspend fun runWithCoroutines(
    requests: Int,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    task: (index: Int) -> IssueResult,
): ConcurrentRunResult {
    val recorder = OutcomeRecorder()
    val arrived = AtomicInteger(0)
    val allArrived = CompletableDeferred<Unit>()
    val startGate = CompletableDeferred<Unit>()
    var startedAt = 0L

    withTimeout(2.minutes) {
        coroutineScope {
            repeat(requests) { index ->
                launch(dispatcher) {
                    if (arrived.incrementAndGet() == requests) allArrived.complete(Unit)
                    startGate.await()
                    recorder.record { task(index) }
                }
            }
            allArrived.await()
            startedAt = System.nanoTime()
            startGate.complete(Unit)
        }
    }

    return recorder.result(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt))
}

/** 두 러너가 공유하는 결과·예외·동시 실행 수 집계 */
private class OutcomeRecorder {
    private val outcomes = ConcurrentHashMap<String, AtomicInteger>()
    private val errorSamples = ConcurrentHashMap<String, String>()
    private val inFlight = AtomicInteger(0)
    private val maxInFlight = AtomicInteger(0)

    fun record(call: () -> IssueResult) {
        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
        val key = try {
            outcomeKey(call()::class)
        } catch (e: Exception) {
            "ERROR:${e.javaClass.simpleName}".also { key ->
                errorSamples.putIfAbsent(key, rootCauseOf(e).let { "${it.javaClass.simpleName}: ${it.message}" })
            }
        } finally {
            inFlight.decrementAndGet()
        }
        outcomes.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
    }

    fun result(elapsedMillis: Long) = ConcurrentRunResult(
        outcomes = outcomes.mapValues { it.value.get() }.toSortedMap(),
        elapsedMillis = elapsedMillis,
        errorSamples = errorSamples.toMap(),
        maxInFlight = maxInFlight.get(),
    )
}

private fun rootCauseOf(e: Throwable): Throwable = generateSequence(e) { it.cause }.last()
