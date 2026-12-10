package com.example.commerce.coupon.measure

import com.example.commerce.coupon.MySqlTestcontainersConfig
import com.example.commerce.coupon.RedisTestcontainersConfig
import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponRepository
import com.example.commerce.coupon.issue.NoSyncCouponIssuer
import com.example.commerce.coupon.issue.RequestRunner
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.testcontainers.containers.output.OutputFrame
import org.testcontainers.mysql.MySQLContainer
import java.io.File
import java.sql.DriverManager

/**
 * A0 데드락 원인 확정. MySQL이 데드락마다 남기는 상세 덤프(innodb_print_all_deadlocks)를 전부 모아,
 * 두 트랜잭션이 각각 어떤 문장을 실행하다 어떤 락을 쥐고 무엇을 기다렸는지로 분류해 센다.
 * - SHOW ENGINE INNODB STATUS는 마지막 데드락 한 건만 보여 줘서, 나머지 수백 건이 같은 패턴인지 말할 수 없다
 * - 덤프의 머리글("*** (1) TRANSACTION:" 등)은 [Note] 등급이라 log_error_verbosity를 3으로 올려야 남는다
 * - 두 설정 모두 동적 변수라 컨테이너를 따로 띄우지 않고 root로 접속해 켠다(Testcontainers는 root 비밀번호를 같은 값으로 둔다)
 */
@EnabledIf(MeasureEnabled::class)
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class)
class A0DeadlockMeasurement(
    @Autowired private val mysql: MySQLContainer,
    @Autowired private val issuer: NoSyncCouponIssuer,
    @Autowired private val couponRepository: CouponRepository,
) : FunSpec({

    test("A0 100장 / 1,000명: 데드락 전부를 쥔 락·기다린 락으로 분류") {
        DriverManager.getConnection(mysql.jdbcUrl, "root", mysql.password).use { connection ->
            connection.createStatement().use {
                it.execute("SET GLOBAL innodb_print_all_deadlocks = ON")
                it.execute("SET GLOBAL log_error_verbosity = 3")
            }
        }

        val report = StringBuilder()
        repeat(ROUNDS) { round ->
            // 덤프는 컨테이너 stderr(에러 로그)로 나온다. 이번 회차에 새로 쌓인 부분만 본다
            val offset = mysql.getLogs(OutputFrame.OutputType.STDERR).length
            val couponId = couponRepository.save(Coupon(name = "A0 데드락 측정 $round", totalQuantity = 100)).id!!
            val run = RequestRunner.THREADS.run(1_000) { i -> issuer.issue(couponId, 10_000_000L + round * 1_000L + i) }
            val log = mysql.getLogs(OutputFrame.OutputType.STDERR).substring(offset)

            val deadlocks = parseDeadlocks(log)
            val lockErrors = run.outcomes.filterKeys { it.startsWith("ERROR:") }.values.sum()
            report.appendLine("회차 ${round + 1}: 결과 ${run.outcomes}, 데드락 덤프 ${deadlocks.size}건")
            deadlocks.groupingBy { it.signature() }.eachCount().forEach { (signature, count) ->
                report.appendLine("  $count 건 | $signature")
            }

            // 앱이 받은 락 예외가 모두 데드락 덤프로 설명되는지(락 대기 타임아웃 등 다른 원인이 섞이지 않았는지)
            deadlocks.size shouldBe lockErrors
            if (round == 0) File("build/measure/a0-deadlock-sample.log").apply { parentFile.mkdirs() }.writeText(log.take(SAMPLE_CHARS))
        }
        println(report)
        File("build/measure/a0-deadlock.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
    }
}) {
    companion object {
        private const val ROUNDS = 3
        private const val SAMPLE_CHARS = 20_000
    }
}

/** 데드락에 얽힌 트랜잭션 하나: 실행 중이던 문장, 그때까지 쓴 undo 수(앞서 끝낸 쓰기 수), 쥔 락, 기다린 락 */
data class DeadlockSide(val statement: String, val undoEntries: Int?, val holds: String?, val waits: String?) {
    override fun toString() = "$statement(undo ${undoEntries ?: "-"}) 쥔 락 [${holds ?: "-"}] 기다린 락 [${waits ?: "-"}]"
}

data class Deadlock(val sides: List<DeadlockSide>, val rolledBack: Int?) {
    /** 같은 모양의 데드락끼리 묶기 위한 키. 트랜잭션 번호 순서는 의미가 없어 정렬한다 */
    fun signature(): String = sides.map { it.toString() }.sorted().joinToString("  <->  ")
}

private val RECORD_LOCK = Regex("""index (\S+) of table `[^`]+`\.`([^`]+)`.* (lock[ _]mode \S+(?: locks rec but not gap| locks gap before rec)?)""")
private val UNDO = Regex("""undo log entries (\d+)""")
private val ROLL_BACK = Regex("""WE ROLL BACK TRANSACTION \((\d+)\)""")

/** "lock mode S locks rec but not gap" → "coupon.PRIMARY S rec-only" */
private fun recordLock(line: String): String? =
    RECORD_LOCK.find(line)?.destructured?.let { (index, table, mode) ->
        val kind = when {
            mode.endsWith("locks rec but not gap") -> " rec-only"
            mode.endsWith("locks gap before rec") -> " gap"
            else -> " next-key"
        }
        "$table.$index ${mode.substringAfter("mode ").substringBefore(' ')}$kind"
    }

/** innodb_print_all_deadlocks 덤프를 데드락 단위로 나눠 읽는다 */
fun parseDeadlocks(log: String): List<Deadlock> =
    log.split("Transactions deadlock detected").drop(1).map { block ->
        val sides = mutableListOf<DeadlockSide>()
        var current: DeadlockSide? = null
        var section = ""
        var statementNext = false
        block.lineSequence().forEach { line ->
            when {
                Regex("""\*\*\* \(\d+\) TRANSACTION:""").containsMatchIn(line) -> {
                    current?.let(sides::add)
                    current = DeadlockSide(statement = "?", undoEntries = null, holds = null, waits = null)
                    section = "trx"
                }
                line.contains("HOLDS THE LOCK(S):") -> section = "holds"
                line.contains("WAITING FOR THIS LOCK TO BE GRANTED:") -> section = "waits"
                line.startsWith("MySQL thread id") -> statementNext = true
                statementNext -> {
                    // 문장은 앞 세 단어만(update coupon set / insert into coupon_issue): 값까지 넣으면 묶이지 않는다
                    current = current?.copy(statement = line.trim().split(Regex("\\s+")).take(3).joinToString(" "))
                    statementNext = false
                }
                section == "trx" && UNDO.containsMatchIn(line) ->
                    current = current?.copy(undoEntries = UNDO.find(line)!!.groupValues[1].toInt())
                line.startsWith("RECORD LOCKS") && section == "holds" && current?.holds == null ->
                    current = current?.copy(holds = recordLock(line))
                line.startsWith("RECORD LOCKS") && section == "waits" && current?.waits == null ->
                    current = current?.copy(waits = recordLock(line))
            }
        }
        current?.let(sides::add)
        Deadlock(sides, ROLL_BACK.find(block)?.groupValues?.get(1)?.toInt())
    }
