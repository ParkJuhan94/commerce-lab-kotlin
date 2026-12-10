package com.example.commerce.coupon.exposed

import org.jetbrains.exposed.v1.spring7.transaction.SpringTransactionManager
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.lang.reflect.UndeclaredThrowableException
import javax.sql.DataSource

/**
 * Exposed 전용 트랜잭션 실행기. JPA와 같은 DataSource를 쓰되 트랜잭션 매니저는 따로 둔다.
 *
 * SpringTransactionManager·TransactionTemplate을 그대로 빈으로 등록하지 않는다. Boot의 JPA 트랜잭션 매니저와
 * TransactionTemplate 자동 구성은 같은 타입의 빈이 하나라도 있으면(@ConditionalOnMissingBean) 빠지므로,
 * 기존 방식(A1·A2·B·C)이 쓰는 트랜잭션이 Exposed 매니저로 바뀌어 버린다. 그래서 자체 타입으로 감싸 노출한다.
 */
@Component
class ExposedTransactions(dataSource: DataSource) {
    private val transactionTemplate = TransactionTemplate(SpringTransactionManager(dataSource))

    /**
     * Exposed의 SQL 예외(ExposedSQLException)는 SQLException을 상속한 Java checked 예외다. TransactionTemplate은 콜백이
     * checked 예외를 던지면 롤백한 뒤 UndeclaredThrowableException으로 감싸 던지므로, 호출하는 쪽이 원래 예외로 잡을 수 있게 꺼낸다.
     * Kotlin에는 checked 예외가 없어 컴파일러가 이 차이를 알려 주지 않는다(JPA는 Spring이 런타임 예외로 변환해 주어 드러나지 않았다).
     */
    fun <T : Any> execute(block: () -> T): T =
        try {
            transactionTemplate.execute { block() }
        } catch (e: UndeclaredThrowableException) {
            throw e.undeclaredThrowable
        }
}
