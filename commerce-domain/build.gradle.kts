plugins {
    `java-library`
    kotlin("plugin.jpa")
    id("com.google.devtools.ksp")
}

dependencies {
    api("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    // 엔티티의 Q타입을 여기서 만든다(KSP는 자기 모듈 소스만 읽는다). 쿼리는 commerce-query가 짠다
    api("io.github.openfeign.querydsl:querydsl-core")
    ksp("io.github.openfeign.querydsl:querydsl-ksp-codegen")
}

// 엔티티는 일반 class로 두고(data class 금지) 프록시·지연 로딩이 필요한 어노테이션만 open 처리한다
allOpen {
    annotation("jakarta.persistence.Entity")
    annotation("jakarta.persistence.MappedSuperclass")
    annotation("jakarta.persistence.Embeddable")
}

dependencies {
    testImplementation("io.kotest:kotest-runner-junit5:6.0.0")
    testImplementation("io.kotest:kotest-assertions-core:6.0.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
