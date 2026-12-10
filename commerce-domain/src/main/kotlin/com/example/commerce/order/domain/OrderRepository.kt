package com.example.commerce.order.domain

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query

interface OrderRepository : JpaRepository<Order, Long> {
    /**
     * 결제·환불·구매확정은 주문 행을 SELECT ... FOR UPDATE로 잡고 한다. 같은 주문의 요청이 줄을 서서,
     * 누적 환불이 결제액을 넘거나 구매확정이 두 번 되는 일을 재시도 없이 막는다. 항목은 락을 잡은 뒤 지연 로딩한다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    fun findByIdForUpdate(id: Long): Order?
}
