package com.example.commerce.settlement.domain

import java.time.DayOfWeek
import java.time.LocalDate

/**
 * 영업일 달력: 주말과 공휴일을 뺀다. 입금 예정일 = 정산일 + 2영업일.
 *
 * 공휴일은 코드 상수로 둔다(테이블 아님, 사용자 선택). 바뀌면 코드를 고쳐 배포한다.
 * 목록이 없는 해의 날짜를 물으면 주말만 빼고 넘어가지 않고 바로 예외로 멈춘다(공휴일에 입금일이 잡히는 것보다 낫다).
 *
 * 2026~2027 관공서 공휴일(대체공휴일 포함, 임시공휴일·근로자의 날 제외). 설·추석은 일요일과 겹칠 때만, 나머지 국경일·어린이날·
 * 부처님오신날·성탄절은 토·일과 겹칠 때 대체공휴일이 생긴다(현충일은 대체 없음).
 */
object BusinessCalendar {
    private val HOLIDAYS: Map<Int, Set<LocalDate>> = mapOf(
        2026 to dates(
            2026,
            "01-01", // 신정
            "02-16", "02-17", "02-18", // 설날 연휴
            "03-01", "03-02", // 삼일절(일) · 대체
            "05-05", // 어린이날
            "05-24", "05-25", // 부처님오신날(일) · 대체
            "06-03", // 전국동시지방선거
            "06-06", // 현충일(토, 대체 없음)
            "08-15", "08-17", // 광복절(토) · 대체
            "09-24", "09-25", "09-26", // 추석 연휴(토는 대체 없음)
            "10-03", "10-05", // 개천절(토) · 대체
            "10-09", // 한글날
            "12-25", // 성탄절
        ),
        2027 to dates(
            2027,
            "01-01", // 신정
            "02-06", "02-07", "02-08", "02-09", // 설날 연휴(일요일 겹침) · 대체
            "03-01", // 삼일절
            "05-05", // 어린이날
            "05-13", // 부처님오신날
            "06-06", // 현충일(일, 대체 없음)
            "08-15", "08-16", // 광복절(일) · 대체
            "09-14", "09-15", "09-16", // 추석 연휴
            "10-03", "10-04", // 개천절(일) · 대체
            "10-09", "10-11", // 한글날(토) · 대체
            "12-25", "12-27", // 성탄절(토) · 대체
        ),
    )

    fun isBusinessDay(date: LocalDate): Boolean {
        val holidays = checkNotNull(HOLIDAYS[date.year]) { "${date.year}년 공휴일 목록이 없다(BusinessCalendar에 추가해야 한다): $date" }
        return date.dayOfWeek != DayOfWeek.SATURDAY && date.dayOfWeek != DayOfWeek.SUNDAY && date !in holidays
    }

    /** [date] 다음 날부터 세어 [days]번째 영업일. [date] 자체가 휴일이어도 세는 방식은 같다 */
    fun plusBusinessDays(date: LocalDate, days: Int): LocalDate {
        require(days >= 0) { "영업일 수는 0 이상이어야 한다: $days" }
        var result = date
        var left = days
        while (left > 0) {
            result = result.plusDays(1)
            if (isBusinessDay(result)) left--
        }
        return result
    }

    private fun dates(year: Int, vararg monthDays: String): Set<LocalDate> =
        monthDays.map { LocalDate.parse("$year-$it") }.toSet()
}
