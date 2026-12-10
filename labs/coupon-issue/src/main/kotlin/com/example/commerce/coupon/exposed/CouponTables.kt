package com.example.commerce.coupon.exposed

import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.javatime.datetime

/**
 * Exposed DSL용 테이블 매핑. 스키마는 JPA 엔티티(Coupon·CouponIssue)가 소유하고, 여기서는 같은 테이블을 읽고 쓰기만 한다.
 * - DDL을 만들지 않으므로 유니크 제약·FK는 선언하지 않는다(DB에는 JPA가 만든 제약이 그대로 있다)
 * - 엔티티가 아니라 테이블 객체라 영속성 컨텍스트·더티 체킹·지연 로딩이 없다. 쓴 SQL이 곧 실행되는 SQL이다
 */
object CouponTable : LongIdTable("coupon") {
    val totalQuantity = integer("total_quantity")
    val issuedCount = integer("issued_count")
}

object CouponIssueTable : LongIdTable("coupon_issue") {
    val couponId = long("coupon_id")
    val userId = long("user_id")
    val issuedAt = datetime("issued_at")
}
