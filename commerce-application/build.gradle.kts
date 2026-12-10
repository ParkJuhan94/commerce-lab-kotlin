// 주문·아웃박스·정산 원장 유스케이스. 실행 앱(commerce-api·commerce-batch)이 함께 쓴다
plugins {
    `java-library`
    // 테스트 도구(MySQL 컨테이너·시계·주문 장면)를 api·batch 테스트가 같이 쓴다
    `java-test-fixtures`
}

dependencies {
    api(project(":commerce-domain"))
    // 아웃박스 payload(JSON). JsonMapper 빈은 이 스타터의 자동 구성이 만든다
    api("org.springframework.boot:spring-boot-starter-jackson")
    implementation("tools.jackson.module:jackson-module-kotlin")

    testFixturesImplementation("org.springframework.boot:spring-boot-starter-test")
    testFixturesImplementation("org.springframework.boot:spring-boot-testcontainers")
    testFixturesImplementation("org.testcontainers:testcontainers-mysql")
}
