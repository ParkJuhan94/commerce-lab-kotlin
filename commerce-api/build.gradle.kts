// 커머스 실행 앱: 주문·모의 결제·환불·구매확정 API. Redis 없이 MySQL만 쓴다
plugins {
    id("org.springframework.boot")
}

dependencies {
    implementation(project(":commerce-application"))
    implementation(project(":commerce-query"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("tools.jackson.module:jackson-module-kotlin")
    runtimeOnly("com.mysql:mysql-connector-j")

    testImplementation(testFixtures(project(":commerce-application")))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mysql")
    testImplementation("io.kotest:kotest-runner-junit5:6.0.0")
    testImplementation("io.kotest:kotest-assertions-core:6.0.0")
    testImplementation("io.kotest:kotest-extensions-spring:6.0.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// 한 달 원장 3,100만 줄 측정(CategoryMonthScaleMeasurement)은 -Pmonthscale(전체) 또는 -Pmonthscale=seller(판매자 한 명 조회만)일 때 그 스펙만 돈다
// (디스크 약 12GB, 다른 스펙의 MySQL 컨테이너와 메모리를 나누지 않게)
tasks.withType<Test> {
    providers.gradleProperty("monthscale").orNull?.let {
        systemProperty("settlement.measure.monthscale", it.ifEmpty { "all" })
        include("**/CategoryMonthScaleMeasurement*")
    }
}
