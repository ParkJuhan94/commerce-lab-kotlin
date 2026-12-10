package com.example.commerce

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.mysql.MySQLContainer

/** 실제 InnoDB 행 락으로 동시 환불·구매확정·쿠폰 사용을 검증하려고 MySQL 컨테이너를 쓴다 */
@TestConfiguration(proxyBeanMethods = false)
class MySqlTestcontainersConfig {
    @Bean
    @ServiceConnection
    fun mysql(): MySQLContainer = MySQLContainer("mysql:8.4")
}
