package com.example.commerce

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import java.time.Clock

@SpringBootApplication
class CommerceApplication {
    /** 구매확정·결제 시각. 자동확정 Job(PR3) 테스트에서 시각을 바꿔 끼우려고 빈으로 둔다 */
    @Bean
    fun clock(): Clock = Clock.systemDefaultZone()
}

fun main(args: Array<String>) {
    runApplication<CommerceApplication>(*args)
}
