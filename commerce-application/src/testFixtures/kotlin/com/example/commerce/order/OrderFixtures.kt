package com.example.commerce.order

import com.example.commerce.coupon.domain.Coupon
import com.example.commerce.coupon.domain.CouponIssue
import com.example.commerce.coupon.domain.CouponIssueRepository
import com.example.commerce.coupon.domain.CouponRepository
import com.example.commerce.coupon.domain.CouponScope
import com.example.commerce.coupon.domain.DiscountBurden
import com.example.commerce.coupon.domain.DiscountType
import com.example.commerce.product.domain.Category
import com.example.commerce.product.domain.CategoryRepository
import com.example.commerce.product.domain.Product
import com.example.commerce.product.domain.ProductRepository
import com.example.commerce.seller.domain.Seller
import com.example.commerce.seller.domain.SellerRepository
import org.springframework.stereotype.Component

/**
 * 판매자·카테고리·상품·쿠폰은 등록 API가 없어 테스트가 저장소로 직접 넣는다.
 * 기본 장면: 판매자 A 30,000원 상품(A 부담 3,000원 쿠폰) + A 10,000원 상품 + B 20,000원 상품, 장바구니 10% 최대 5,000원
 */
@Component
class OrderFixtures(
    private val sellerRepository: SellerRepository,
    private val categoryRepository: CategoryRepository,
    private val productRepository: ProductRepository,
    private val couponRepository: CouponRepository,
    private val couponIssueRepository: CouponIssueRepository,
) {
    fun scene(): Scene {
        val sellerA = sellerRepository.save(Seller("판매자 A")).id!!
        val sellerB = sellerRepository.save(Seller("판매자 B")).id!!
        val appliance = categoryRepository.save(Category(name = "가전", commissionRateBp = 700)).id!!
        val food = categoryRepository.save(Category(name = "식품", commissionRateBp = 1_000)).id!!
        return Scene(
            sellerA = sellerA,
            sellerB = sellerB,
            productA1 = productRepository.save(Product(sellerA, appliance, "A 청소기", 30_000)).id!!,
            productA2 = productRepository.save(Product(sellerA, food, "A 커피", 10_000)).id!!,
            productB = productRepository.save(Product(sellerB, food, "B 견과", 20_000)).id!!,
            sellerCoupon = couponRepository.save(
                Coupon(name = "A 3천원", totalQuantity = 100, discountValue = 3_000, scope = CouponScope.PRODUCT, burden = DiscountBurden.SELLER, sellerId = sellerA),
            ),
            cartCoupon = couponRepository.save(
                Coupon(name = "10% 최대 5천원", totalQuantity = 100, discountType = DiscountType.RATE, discountValue = 1_000, maxDiscountAmount = 5_000),
            ),
        )
    }

    fun issue(coupon: Coupon, userId: Long): Long = couponIssueRepository.save(CouponIssue(coupon = coupon, userId = userId)).id!!

    data class Scene(
        val sellerA: Long,
        val sellerB: Long,
        val productA1: Long,
        val productA2: Long,
        val productB: Long,
        val sellerCoupon: Coupon,
        val cartCoupon: Coupon,
    )
}
