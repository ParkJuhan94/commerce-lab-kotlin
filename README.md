# coupon-issue-kotlin

선착순 쿠폰 발급의 동시성 제어 방식을 Kotlin + Spring Boot로 구현하고, 같은 정합성 테스트로 비교하는 개인 실습 레포입니다.

## 진행 상황

- [x] 프로젝트 뼈대: Boot 4.1.3 · Kotlin 2.3.21 · Gradle Kotlin DSL
- [x] `Coupon`·`CouponIssue` 엔티티, `(coupon_id, user_id)` 유니크 제약
- [x] Testcontainers MySQL 위에서 도는 Kotest 테스트
- [ ] 발급 API와 동시성 방식 비교 (A0 동기화 없음 / A1 비관적 락 / A2 조건부 UPDATE / B Redisson 분산락 / C Redis 원자 연산)

## 요구사항

정해진 수량, 1인 1매, 매진 시 종료. 모든 방식에 같은 테스트를 적용합니다.

- 수량 100장 쿠폰에 서로 다른 사용자 1,000명이 동시에 요청 → 발급 행 정확히 100개
- 같은 사용자가 10번 동시에 요청 → 정확히 1장

## 실행

Docker가 필요합니다(Testcontainers가 MySQL을 띄웁니다).

```bash
./gradlew test
```

## 설계 메모

- 엔티티는 `data class`가 아닌 일반 class입니다. `equals/hashCode/toString`이 모든 필드를 쓰면 프록시·지연 로딩과 충돌합니다
- `kotlin-jpa`가 인자 없는 생성자를, `allOpen`이 `@Entity`·`@MappedSuperclass`·`@Embeddable`의 `final` 해제를 맡습니다
- `id`는 `Long? = null`로 두어 저장 전에는 값이 없음을 타입으로 드러냅니다
- 컴파일러 옵션 `-Xannotation-default-target=param-property`: 생성자 프로퍼티의 어노테이션을 파라미터와 필드 양쪽에 적용합니다(KT-73255)
