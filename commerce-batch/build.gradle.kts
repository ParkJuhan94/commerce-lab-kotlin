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

// 정산 규모 측정 스펙(-Pmeasure일 때만)의 조건: -Pchunk=500 -Pdist=uniform,skewed -Pcases=chunk,sql,ID_RANGE:4
// -Pmarking=ENTITY|BULK -Pjdbcbatch=0(Hibernate JDBC 배치 끄기, 기본 1000) -Pbufferpool=1G
tasks.withType<Test> {
    // 편중 분포에서 chunk(판매자 100명) 하나가 원장 엔티티 50만 개를 쥐어 기본 힙(512MB)에서 OOM이 났다. 측정 때만 키운다(-Pheap, 기본 3g)
    if (providers.gradleProperty("measure").isPresent) maxHeapSize = providers.gradleProperty("heap").getOrElse("3g")
    listOf("chunk", "dist", "cases", "marking", "jdbcbatch", "bufferpool").forEach { key ->
        providers.gradleProperty(key).orNull?.let { systemProperty("settlement.measure.$key", it) }
    }
}
