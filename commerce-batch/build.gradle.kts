// 정산 배치 앱: 자동확정·일 정산·모의 지급 Job. Job 하나를 돌리고 끝나는 실행 단위다(스케줄은 외부 cron·K8s CronJob)
plugins {
    id("org.springframework.boot")
}

dependencies {
    implementation(project(":commerce-application"))
    // Boot 4의 spring-boot-starter-batch는 메타데이터를 메모리에 둔다. 실행 이력·restart가 DB에 남도록 JDBC 잡 리포지토리 스타터를 쓴다
    implementation("org.springframework.boot:spring-boot-starter-batch-jdbc")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    runtimeOnly("com.mysql:mysql-connector-j")

    testImplementation(testFixtures(project(":commerce-application")))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mysql")
    testImplementation("io.kotest:kotest-runner-junit5:6.0.0")
    testImplementation("io.kotest:kotest-assertions-core:6.0.0")
    testImplementation("io.kotest:kotest-extensions-spring:6.0.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
