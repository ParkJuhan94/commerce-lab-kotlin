package com.example.commerce.coupon.issue

import com.example.commerce.coupon.domain.CouponIssue
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

/**
 * A0: 동기화 없음. 동시에 들어온 요청이 같은 issuedCount를 읽고 각자 검사를 통과해 초과 발급된다.
 * 정합성 테스트가 이 버그를 잡는지 확인하려고 일부러 남겨 둔 방식이다.
 *
 * 트랜잭션은 @Transactional 대신 TransactionTemplate으로 연다. 유니크 위반 예외를 트랜잭션 "밖"에서 잡아
 * ALREADY_ISSUED로 바꿔야 하기 때문이다(안에서 잡으면 롤백 전용 상태로 커밋을 시도해 다른 예외가 난다).
 */
@Service
class NoSyncCouponIssuer(
    private val couponRepository: CouponRepository,
    private val couponIssueRepository: CouponIssueRepository,
    private val transactionTemplate: TransactionTemplate,
) : CouponIssuer {
    override val strategy = IssueStrategy.A0_NO_SYNC

    override fun issue(couponId: Long, userId: Long): IssueResult =
        try {
            transactionTemplate.execute { issueInTransaction(couponId, userId) }!!
        } catch (e: DataIntegrityViolationException) {
            // 같은 사용자의 동시 요청이 exists 확인을 함께 통과한 경우: (coupon_id, user_id) 유니크 제약이 막는다
            IssueResult.AlreadyIssued
        }

    private fun issueInTransaction(couponId: Long, userId: Long): IssueResult {
        val coupon = couponRepository.findByIdOrNull(couponId)
            ?: return IssueResult.CouponNotFound

        if (couponIssueRepository.existsByCouponIdAndUserId(couponId, userId)) return IssueResult.AlreadyIssued
        if (coupon.isSoldOut()) return IssueResult.SoldOut

        coupon.increaseIssuedCount() // 더티 체킹이 UPDATE ... SET issued_count = <읽은 값 + 1>로 덮어쓴다
        val issued = couponIssueRepository.saveAndFlush(CouponIssue(coupon = coupon, userId = userId))
        return IssueResult.Issued(issued.id!!)
    }
}
