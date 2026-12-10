package com.example.commerce.coupon.issue

import com.example.commerce.coupon.exposed.CouponIssueTable
import com.example.commerce.coupon.exposed.CouponTable
import com.example.commerce.coupon.exposed.ExposedTransactions
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.springframework.stereotype.Service
import java.time.LocalDateTime

/**
 * A2를 Exposed DSL로 다시 구현한 것. 쿼리 순서·중복 확인 위치는 JPA 버전(ConditionalUpdateCouponIssuer)과 같다.
 * JPA 버전과 다른 점
 * - 조건부 UPDATE가 JPQL 문자열이 아니라 타입이 있는 코드다(컬럼 이름·비교 연산을 컴파일러가 확인한다)
 * - 영속성 컨텍스트가 없다. INSERT가 flush 시점이 아니라 호출한 줄에서 바로 나가고, 쿠폰 프록시(getReferenceById) 없이 FK 값만 넣는다
 * - 예외 변환이 없다. 유니크 위반이 DataIntegrityViolationException이 아니라 ExposedSQLException(MySQL 오류 코드 1062)으로 온다
 */
@Service
class ExposedConditionalUpdateCouponIssuer(
    private val exposedTransactions: ExposedTransactions,
) : CouponIssuer {
    override val strategy = IssueStrategy.A2_EXPOSED_CONDITIONAL_UPDATE

    override fun issue(couponId: Long, userId: Long): IssueResult =
        try {
            exposedTransactions.execute { issueInTransaction(couponId, userId) }
        } catch (e: ExposedSQLException) {
            // 같은 사용자의 동시 요청이 중복 확인을 함께 통과한 경우. 롤백으로 증가분도 취소된다
            if (e.errorCode == MYSQL_DUPLICATE_ENTRY) IssueResult.AlreadyIssued else throw e
        }

    private fun issueInTransaction(couponId: Long, userId: Long): IssueResult {
        val alreadyIssued = CouponIssueTable.select(CouponIssueTable.id)
            .where { (CouponIssueTable.couponId eq couponId) and (CouponIssueTable.userId eq userId) }
            .limit(1)
            .any()
        if (alreadyIssued) return IssueResult.AlreadyIssued

        val updated = CouponTable.update({ (CouponTable.id eq couponId) and (CouponTable.issuedCount less CouponTable.totalQuantity) }) {
            it[issuedCount] = issuedCount + 1
        }
        if (updated == 0) {
            // 영향 행 0은 매진과 쿠폰 없음을 구분하지 못한다. 실패한 경우에만 한 번 더 확인한다
            val exists = CouponTable.select(CouponTable.id).where { CouponTable.id eq couponId }.any()
            return if (exists) IssueResult.SoldOut else IssueResult.CouponNotFound
        }

        val issueId = CouponIssueTable.insertAndGetId {
            it[CouponIssueTable.couponId] = couponId
            it[CouponIssueTable.userId] = userId
            it[issuedAt] = LocalDateTime.now()
        }
        return IssueResult.Issued(issueId.value)
    }

    private companion object {
        /** MySQL ER_DUP_ENTRY */
        const val MYSQL_DUPLICATE_ENTRY = 1062
    }
}
