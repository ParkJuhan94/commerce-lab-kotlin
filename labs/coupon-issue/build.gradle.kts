// 선착순 쿠폰 발급의 동시성 제어 비교 실험. Redis·Exposed 의존성은 커머스 앱에 번지지 않게 여기에만 둔다
plugins {
    id("org.springframework.boot")
}

dependencies {
    implementation(project(":commerce-domain"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("tools.jackson.module:jackson-module-kotlin")
    // B: 분산락. 4.8.0은 Boot 4.1(DataRedisConnectionDetails)용 자동 구성을 포함한다
    implementation("org.redisson:redisson-spring-boot-starter:4.8.0")
    // B·C: Redis 다운 때 빨리 실패시키고 DB 방식으로 우회한다(RedisFallbackGuard). 스타터·AOP 없이 코어만 쓴다
    implementation("io.github.resilience4j:resilience4j-circuitbreaker:2.4.0")
    // A2_EXPOSED: 같은 조건부 UPDATE를 Exposed DSL로. starter 대신 Spring 7용 트랜잭션 매니저만 쓴다(ExposedTransactions 참고)
    implementation("org.jetbrains.exposed:exposed-jdbc:1.6.1")
    implementation("org.jetbrains.exposed:exposed-java-time:1.6.1")
    implementation("org.jetbrains.exposed:spring7-transaction:1.6.1")
    runtimeOnly("com.mysql:mysql-connector-j")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // Boot 4는 @WebMvcTest·@AutoConfigureMockMvc가 별도 모듈로 나뉘었다
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mysql")
    // Redis 장애 측정: 앱과 Redis 사이에 프록시를 두고 연결 끊김·응답 없음을 주입한다(RedisFailureMeasurement)
    testImplementation("org.testcontainers:testcontainers-toxiproxy")
    testImplementation("io.kotest:kotest-runner-junit5:6.0.0")
    testImplementation("io.kotest:kotest-assertions-core:6.0.0")
    testImplementation("io.kotest:kotest-extensions-spring:6.0.0")
    testImplementation("io.mockk:mockk:1.14.5")
    // 정합성 테스트의 코루틴 러너(버전은 Boot BOM이 관리)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
