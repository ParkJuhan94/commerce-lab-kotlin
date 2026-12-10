package com.example.commerce

import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import java.time.Clock
import kotlin.system.exitProcess

/**
 * 정산 배치 앱. `--spring.batch.job.name=<Job> <파라미터>`로 Job 하나를 돌리고 종료 코드와 함께 끝난다(실패면 0이 아님).
 * 스케줄은 앱 밖(cron·K8s CronJob)에서 매일 자동확정 → 정산 → 지급 순서로 부른다.
 *
 * 예: `--spring.batch.job.name=dailySettlementJob settlementDate=2026-12-11,java.time.LocalDate`
 *
 * 주문·원장 유스케이스(commerce-application)를 같이 스캔하려고 패키지를 `com.example.commerce`에 둔다.
 */
@SpringBootApplication
class CommerceBatchApplication {
    @Bean
    fun clock(): Clock = Clock.systemDefaultZone()
}

fun main(args: Array<String>) {
    exitProcess(SpringApplication.exit(runApplication<CommerceBatchApplication>(*args)))
}
