package com.example.commerce.coupon.issue

import com.example.commerce.coupon.domain.CouponIssue
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

/**
 * A1: 비관적 락. 쿠폰 행을 SELECT ... FOR UPDATE로 먼저 잠근 뒤 A0과 같은 순서(중복 → 매진 → 증가 → INSERT)로 처리한다.
 * - 락을 쥔 뒤 읽으므로 issuedCount가 최신 커밋 값이고, 같은 쿠폰의 요청은 이 행 락 순서대로 한 줄로 선다
 * - 쿠폰 행 X락을 INSERT보다 먼저 잡으므로, A0에서 본 "FK 검사 S락 → UPDATE X락 대기" 교착이 생기지 않는다
 * - 중복 확인도 락 안에서 하므로 유니크 위반은 거의 나지 않지만, 마지막 방어선으로 A0과 같게 처리해 둔다
 */
@Service
class PessimisticLockCouponIssuer(
    private val couponRepository: CouponRepository,
    private val couponIssueRepository: CouponIssueRepository,
    private val transactionTemplate: TransactionTemplate,
) : CouponIssuer {
    override val strategy = IssueStrategy.A1_PESSIMISTIC_LOCK

    override fun issue(couponId: Long, userId: Long): IssueResult =
        try {
            transactionTemplate.execute { issueInTransaction(couponId, userId) }!!
        } catch (e: DataIntegrityViolationException) {
            IssueResult.AlreadyIssued
        }

    private fun issueInTransaction(couponId: Long, userId: Long): IssueResult {
        val coupon = couponRepository.findByIdForUpdate(couponId)
            ?: return IssueResult.CouponNotFound

        if (couponIssueRepository.existsByCouponIdAndUserId(couponId, userId)) return IssueResult.AlreadyIssued
        if (coupon.isSoldOut()) return IssueResult.SoldOut

        coupon.increaseIssuedCount() // 락을 쥐고 있으므로 <읽은 값 + 1>로 덮어써도 안전하다
        val issued = couponIssueRepository.saveAndFlush(CouponIssue(coupon = coupon, userId = userId))
        return IssueResult.Issued(issued.id!!)
    }
}
