// 관리자 조회(QueryDSL). 쓰기 유스케이스(commerce-application)와 나눈 읽기 전용 모듈이고 commerce-api만 쓴다
plugins {
    `java-library`
}

dependencies {
    api(project(":commerce-domain"))
    implementation("io.github.openfeign.querydsl:querydsl-jpa")
}
