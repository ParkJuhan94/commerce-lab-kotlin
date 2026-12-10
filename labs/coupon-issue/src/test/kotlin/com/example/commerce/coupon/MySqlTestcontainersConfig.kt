package com.example.commerce.coupon

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.mysql.MySQLContainer

/**
 * 실제 InnoDB 행 락·유니크 제약으로 동시성을 검증하기 위해 H2 대신 MySQL 컨테이너를 쓴다.
 * @ServiceConnection이 접속 정보를 자동으로 주입한다.
 */
@TestConfiguration(proxyBeanMethods = false)
class MySqlTestcontainersConfig {
    @Bean
    @ServiceConnection
    fun mysql(): MySQLContainer = MySQLContainer("mysql:8.4")
}
