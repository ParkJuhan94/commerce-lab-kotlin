plugins {
    kotlin("jvm") version "2.3.21"
    // @Component·@Transactional 대상 클래스를 open으로 만든다(Kotlin 기본 final이면 Spring 프록시 불가)
    kotlin("plugin.spring") version "2.3.21"
    // JPA가 요구하는 인자 없는 생성자를 @Entity·@MappedSuperclass·@Embeddable에 합성한다
    kotlin("plugin.jpa") version "2.3.21"
    id("org.springframework.boot") version "4.1.3"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.example"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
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

kotlin {
    compilerOptions {
        // null 안전성을 Spring 애너테이션(@Nullable 등)까지 엄격하게 적용한다
        freeCompilerArgs.addAll(
            "-Xjsr305=strict",
            // 생성자 프로퍼티의 @Autowired·@Column 등을 파라미터+필드 양쪽에 적용한다(Kotlin 2.4 기본값 예고, KT-73255)
            "-Xannotation-default-target=param-property",
        )
    }
}

// 엔티티는 일반 class로 두고(data class 금지) 프록시·지연 로딩이 필요한 어노테이션만 open 처리한다
allOpen {
    annotation("jakarta.persistence.Entity")
    annotation("jakarta.persistence.MappedSuperclass")
    annotation("jakarta.persistence.Embeddable")
}

tasks.withType<Test> {
    useJUnitPlatform()
    // 측정 스펙(com.example.coupon.measure)은 -Pmeasure를 줄 때만 돈다(MeasureEnabled)
    systemProperty("coupon.measure", providers.gradleProperty("measure").isPresent.toString())
}
