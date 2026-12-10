package com.example.commerce.coupon.issue

import com.example.commerce.coupon.domain.CouponIssue
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

/**
 * A2: 조건부 UPDATE. `issued_count < total_quantity`인 경우에만 1 올리고, 영향받은 행 수로 성공·매진을 가른다.
 * - 엔티티를 읽지 않으므로 매진 규칙이 Coupon.isSoldOut()이 아니라 SQL 조건에 들어간다(이 방식의 대가)
 * - UPDATE가 쿠폰 행 X락을 INSERT보다 먼저 잡아 A0의 FK 락 교착이 생기지 않는다
 *
 * 중복 확인(exists)은 UPDATE "앞"에 둔다. 동시에 들어온 같은 사용자 요청은 둘 다 확인을 통과할 수 있지만,
 * 뒤 요청의 INSERT가 유니크 위반으로 실패하면 트랜잭션이 롤백되면서 UPDATE로 올린 수량도 함께 취소된다.
 * UPDATE 뒤에 두면 위반은 줄지만 REPEATABLE READ의 읽기 스냅샷 생성 시점에 정합성을 기대게 되고,
 * 이미 받은 사용자도 매진 뒤에는 SOLD_OUT을 받는다(README "A2 중복 확인 위치" 참고).
 */
@Service
class ConditionalUpdateCouponIssuer(
    private val couponRepository: CouponRepository,
    private val couponIssueRepository: CouponIssueRepository,
    private val transactionTemplate: TransactionTemplate,
) : CouponIssuer {
    override val strategy = IssueStrategy.A2_CONDITIONAL_UPDATE

    override fun issue(couponId: Long, userId: Long): IssueResult =
        try {
            transactionTemplate.execute { issueInTransaction(couponId, userId) }!!
        } catch (e: DataIntegrityViolationException) {
            // 같은 사용자의 동시 요청이 exists 확인을 함께 통과한 경우. 롤백으로 증가분도 취소된다
            IssueResult.AlreadyIssued
        }

    private fun issueInTransaction(couponId: Long, userId: Long): IssueResult {
        if (couponIssueRepository.existsByCouponIdAndUserId(couponId, userId)) return IssueResult.AlreadyIssued

        if (couponRepository.increaseIssuedCountIfAvailable(couponId) == 0) {
            // 영향 행 0은 매진과 쿠폰 없음을 구분하지 못한다. 실패한 경우에만 한 번 더 확인한다
            return if (couponRepository.existsById(couponId)) IssueResult.SoldOut else IssueResult.CouponNotFound
        }

        // 쿠폰을 다시 읽지 않고 FK 값만 채우는 프록시로 INSERT한다
        val issued = couponIssueRepository.saveAndFlush(CouponIssue(coupon = couponRepository.getReferenceById(couponId), userId = userId))
        return IssueResult.Issued(issued.id!!)
    }
}
