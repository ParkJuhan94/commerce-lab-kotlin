package com.example.commerce.coupon.issue

/**
 * 선착순 쿠폰 발급 방식의 공통 계약. 방식마다 구현체를 하나씩 두고 같은 정합성 테스트로 비교한다.
 */
interface CouponIssuer {
    val strategy: IssueStrategy

    fun issue(couponId: Long, userId: Long): IssueResult
}

enum class IssueStrategy(val description: String) {
    A0_NO_SYNC("동기화 없음: 읽고 → 검사 → 증가"),
    A1_PESSIMISTIC_LOCK("비관적 락: SELECT ... FOR UPDATE로 쿠폰 행을 먼저 잠근다"),
    A2_CONDITIONAL_UPDATE("조건부 UPDATE: 수량 검사와 증가를 UPDATE 한 문장으로"),
    A2_EXPOSED_CONDITIONAL_UPDATE("A2를 Exposed DSL로: 같은 조건부 UPDATE, 영속성 컨텍스트 없음"),
    B_REDISSON_LOCK("Redisson 분산락: 락 획득 → 트랜잭션 → 커밋 → 해제"),
    B_LOCK_INSIDE_TX("잘못된 순서의 분산락: 트랜잭션 안에서 락을 잡고 커밋 전에 푼다"),
    C_REDIS_LUA("Redis 원자 연산: Lua 스크립트로 1인 1매·수량 확인과 기록, DB 저장 실패 시 Redis 보상"),
}

/**
 * 발급 결과. 갈래마다 담는 데이터가 달라(발급만 발급 ID를 가진다) enum 대신 sealed 타입으로 둔다.
 * - 쿠폰이 없는 경우도 예외가 아니라 결과로 돌려준다. 호출하는 쪽이 `when`에서 이 갈래를 빠뜨리면 컴파일 오류가 난다
 * - 공유할 상태가 없어 sealed class가 아니라 sealed interface로 둔다
 */
sealed interface IssueResult {
    data class Issued(val couponIssueId: Long) : IssueResult

    data object SoldOut : IssueResult

    data object AlreadyIssued : IssueResult

    data object CouponNotFound : IssueResult
}
