package com.example.commerce.batch.settlement

import org.springframework.batch.core.configuration.annotation.StepScope
import org.springframework.batch.core.job.Job
import org.springframework.batch.core.job.builder.JobBuilder
import org.springframework.batch.core.job.parameters.DefaultJobParametersValidator
import org.springframework.batch.core.repository.JobRepository
import org.springframework.batch.core.step.Step
import org.springframework.batch.core.step.builder.StepBuilder
import org.springframework.batch.core.step.tasklet.Tasklet
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.Clock
import java.time.LocalDate

/**
 * 대조용 일 정산 Job: `dailySettlementJob`과 파라미터·대상·결과가 같고, 정산 Step만 SQL 집계 Tasklet([SqlDailySettlementTasklet])이다.
 * 대사 Step은 같은 빈을 쓴다. 처리 시간과 결과 일치는 측정 스펙과 통합 테스트가 비교한다.
 */
@Configuration(proxyBeanMethods = false)
class DailySettlementSqlJobConfig(
    private val jobRepository: JobRepository,
    private val transactionManager: PlatformTransactionManager,
) {
    @Bean
    fun dailySettlementSqlJob(sqlDailySettlementStep: Step, settlementReconciliationStep: Step): Job =
        JobBuilder(JOB_NAME, jobRepository)
            .validator(DefaultJobParametersValidator(arrayOf(DailySettlementJobConfig.PARAM_SETTLEMENT_DATE), arrayOf()))
            .start(sqlDailySettlementStep)
            .next(settlementReconciliationStep)
            .build()

    @Bean
    fun sqlDailySettlementStep(sqlDailySettlementTasklet: Tasklet): Step =
        StepBuilder("sqlDailySettlementStep", jobRepository)
            .tasklet(sqlDailySettlementTasklet, transactionManager)
            .build()

    @Bean
    @StepScope
    fun sqlDailySettlementTasklet(
        jdbcTemplate: JdbcTemplate,
        clock: Clock,
        @Value("#{jobParameters['${DailySettlementJobConfig.PARAM_SETTLEMENT_DATE}']}") settlementDate: LocalDate,
        @Value("\${commerce.settlement.payout-business-days:2}") payoutBusinessDays: Int,
    ): Tasklet = SqlDailySettlementTasklet(jdbcTemplate, settlementDate, payoutBusinessDays, clock)

    companion object {
        const val JOB_NAME = "dailySettlementSqlJob"
    }
}
