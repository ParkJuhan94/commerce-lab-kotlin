package com.example.commerce.coupon

import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponIssue
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException

// 생성자 주입은 스펙 인스턴스를 만들기 전에 Spring 컨텍스트가 필요해서, 클래스 수준으로 확장을 등록한다
@ApplyExtension(SpringExtension::class)
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(MySqlTestcontainersConfig::class, RedisTestcontainersConfig::class)
class CouponPersistenceTest(
    @Autowired private val couponRepository: CouponRepository,
    @Autowired private val couponIssueRepository: CouponIssueRepository,
) : FunSpec({
    test("쿠폰을 저장하면 id가 채워진다") {
        val coupon = couponRepository.save(Coupon(name = "선착순 100장", totalQuantity = 100))

        coupon.id shouldNotBe null
        coupon.issuedCount shouldBe 0
    }

    test("같은 쿠폰을 같은 사용자에게 두 번 발급하면 유니크 제약이 막는다") {
        val coupon = couponRepository.save(Coupon(name = "1인 1매", totalQuantity = 10))
        couponIssueRepository.saveAndFlush(CouponIssue(coupon = coupon, userId = 1L))

        shouldThrow<DataIntegrityViolationException> {
            couponIssueRepository.saveAndFlush(CouponIssue(coupon = coupon, userId = 1L))
        }
        couponIssueRepository.countByCouponId(coupon.id!!) shouldBe 1L
    }
})
