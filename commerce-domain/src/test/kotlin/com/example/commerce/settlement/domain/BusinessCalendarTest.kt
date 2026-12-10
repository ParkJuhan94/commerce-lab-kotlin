package com.example.commerce.settlement.domain

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class BusinessCalendarTest : FunSpec({
    fun d(text: String): LocalDate = LocalDate.parse(text)

    test("입금 예정일은 정산일 다음 날부터 주말·공휴일을 건너 2영업일째다") {
        BusinessCalendar.plusBusinessDays(d("2026-12-08"), 2) shouldBe d("2026-12-10") // 화 → 목
        BusinessCalendar.plusBusinessDays(d("2026-12-10"), 2) shouldBe d("2026-12-14") // 목 → (금) 토·일 건너 월
        BusinessCalendar.plusBusinessDays(d("2026-12-24"), 2) shouldBe d("2026-12-29") // 성탄절(금)·주말 건너 월(1)·화(2)
        BusinessCalendar.plusBusinessDays(d("2026-12-26"), 2) shouldBe d("2026-12-29") // 토요일 정산도 다음 날부터 센다
    }

    test("연휴·대체공휴일을 건너뛴다") {
        BusinessCalendar.plusBusinessDays(d("2026-02-13"), 2) shouldBe d("2026-02-20") // 설 연휴 16~18
        BusinessCalendar.plusBusinessDays(d("2026-09-23"), 2) shouldBe d("2026-09-29") // 추석 24~26 + 주말
        BusinessCalendar.isBusinessDay(d("2026-03-02")) shouldBe false // 삼일절 대체
        BusinessCalendar.isBusinessDay(d("2026-06-06")) shouldBe false // 현충일(토)
        BusinessCalendar.isBusinessDay(d("2026-06-08")) shouldBe true // 현충일은 대체공휴일 없음
        BusinessCalendar.isBusinessDay(d("2027-02-09")) shouldBe false // 설 연휴 일요일 겹침 대체
        BusinessCalendar.plusBusinessDays(d("2026-12-30"), 2) shouldBe d("2027-01-04") // 해를 넘김(신정·주말)
    }

    test("공휴일 목록이 없는 해는 주말만 빼고 넘어가지 않고 멈춘다") {
        shouldThrow<IllegalStateException> { BusinessCalendar.isBusinessDay(d("2028-01-03")) }
        shouldThrow<IllegalStateException> { BusinessCalendar.plusBusinessDays(d("2027-12-30"), 2) } // 12/31 다음이 2028
    }
})
