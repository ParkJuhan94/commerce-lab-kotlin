import io.spring.gradle.dependencymanagement.dsl.DependencyManagementExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    kotlin("jvm") version "2.3.21" apply false
    // @Component·@Transactional 대상 클래스를 open으로 만든다(Kotlin 기본 final이면 Spring 프록시 불가)
    kotlin("plugin.spring") version "2.3.21" apply false
    // JPA가 요구하는 인자 없는 생성자를 @Entity·@MappedSuperclass·@Embeddable에 합성한다
    kotlin("plugin.jpa") version "2.3.21" apply false
    id("org.springframework.boot") version "4.1.3" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
    // QueryDSL Q타입을 KSP로 만든다(kapt 대신, commerce-domain만)
    id("com.google.devtools.ksp") version "2.3.15" apply false
}

subprojects {
    group = "com.example"
    version = "0.0.1-SNAPSHOT"

    repositories {
        mavenCentral()
    }

    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jetbrains.kotlin.plugin.spring")
    apply(plugin = "io.spring.dependency-management")

    // Boot 플러그인이 없는 라이브러리 모듈도 같은 BOM으로 버전을 맞춘다
    extra["kotlin.version"] = "2.3.21"
    configure<DependencyManagementExtension> {
        imports {
            mavenBom(SpringBootPlugin.BOM_COORDINATES)
            // Boot BOM은 원본 com.querydsl 5.1.0만 관리한다. Hibernate 7을 지원하는 OpenFeign 포크 버전은 포크 BOM으로 맞춘다
            mavenBom("io.github.openfeign.querydsl:querydsl-bom:7.8.2")
        }
    }

    configure<KotlinJvmProjectExtension> {
        jvmToolchain(21)
        compilerOptions {
            // null 안전성을 Spring 애너테이션(@Nullable 등)까지 엄격하게 적용한다
            freeCompilerArgs.addAll(
                "-Xjsr305=strict",
                // 생성자 프로퍼티의 @Autowired·@Column 등을 파라미터+필드 양쪽에 적용한다(Kotlin 2.4 기본값 예고, KT-73255)
                "-Xannotation-default-target=param-property",
            )
        }
    }

    tasks.withType<Test> {
        useJUnitPlatform()
        // 측정 스펙(com.example.commerce.coupon.measure)은 -Pmeasure를 줄 때만 돈다(MeasureEnabled)
        systemProperty("coupon.measure", providers.gradleProperty("measure").isPresent.toString())
    }
}
