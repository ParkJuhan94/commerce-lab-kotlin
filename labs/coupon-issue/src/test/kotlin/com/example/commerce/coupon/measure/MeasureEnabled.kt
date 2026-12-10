package com.example.commerce.coupon.measure

import io.kotest.core.annotation.Condition
import io.kotest.core.spec.Spec
import kotlin.reflect.KClass

/**
 * 측정 스펙은 평소 `./gradlew test`에서 돌지 않는다(컨테이너 기동·출력이 크다).
 * `./gradlew test -Pmeasure --tests 'com.example.commerce.coupon.measure.*'`로 켤 때만 돈다(build.gradle.kts가 시스템 프로퍼티로 넘긴다).
 */
class MeasureEnabled : Condition {
    override fun evaluate(kclass: KClass<out Spec>): Boolean = System.getProperty("coupon.measure") == "true"
}
