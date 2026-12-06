# coupon-issue-kotlin

선착순 쿠폰 발급의 동시성 제어 방식을 Kotlin + Spring Boot로 구현하고, 같은 정합성 테스트로 비교하는 개인 실습 레포입니다.

## 진행 상황

- [x] 프로젝트 뼈대: Boot 4.1.3 · Kotlin 2.3.21 · Gradle Kotlin DSL
- [x] `Coupon`·`CouponIssue` 엔티티, `(coupon_id, user_id)` 유니크 제약
- [x] Testcontainers MySQL 위에서 도는 Kotest 테스트
- [x] A0 동기화 없음: 정합성 테스트가 초과 발급을 잡는 것 확인
- [ ] A1 비관적 락 / A2 조건부 UPDATE / B Redisson 분산락 / C Redis 원자 연산

## 요구사항

정해진 수량, 1인 1매, 매진 시 종료. 모든 방식에 같은 테스트를 적용합니다.

- 수량 100장 쿠폰에 서로 다른 사용자 1,000명이 동시에 요청 → 발급 행 정확히 100개
- 같은 사용자가 10번 동시에 요청 → 정확히 1장

정합성을 보장하는 방식은 최종 상태뿐 아니라 요청별 결과까지 단언합니다(1,000명이면 `ISSUED` 100 + `SOLD_OUT` 900, 같은 사용자면 `ISSUED` 1 + `ALREADY_ISSUED` 9, 예외 0건). 데이터는 맞아도 사용자에게 500을 돌려주는 구현을 걸러내기 위해서입니다.

## 결과

32스레드, HikariCP 기본 풀 10, MySQL 8.4(Testcontainers), 로컬 M 시리즈 Mac 기준입니다.

| 방식 | 100장 / 1,000명 | 같은 사용자 10번 | 비고 |
|---|---|---|---|
| A0 동기화 없음 | 발급 행 167~173, `issued_count` 75~79, 데드락 827~833건 | 1장, 데드락 8~9건 | 초과 발급 + lost update + 데드락 |

### A0에서 만난 함정: JPA flush 순서와 FK 락이 만든 데드락

동기화가 없으니 초과 발급과 lost update는 예상했지만, 요청의 80% 이상이 `Deadlock found when trying to get lock`으로 끝난 것은 예상 밖이었습니다.

- Hibernate는 flush할 때 INSERT를 UPDATE보다 먼저 실행합니다. 코드에서는 `coupon.increaseIssuedCount()`를 먼저 불렀어도 SQL은 `INSERT coupon_issue` → `UPDATE coupon` 순서로 나갑니다
- InnoDB는 `coupon_issue` INSERT의 FK 검사에서 부모 `coupon` 행에 S락을 잡습니다(추정, `SHOW ENGINE INNODB STATUS`로 미확인)
- 두 트랜잭션이 같은 `coupon` 행에 S락을 쥔 채 서로 UPDATE용 X락을 기다려 교착됩니다
- 그래서 같은 사용자의 중복 요청도 대부분 유니크 위반(`ALREADY_ISSUED`로 변환)까지 가지 못하고 데드락으로 끝났습니다(9건 중 8~9건)

A1(`SELECT ... FOR UPDATE`)과 A2(조건부 UPDATE 먼저)는 `coupon` 행의 X락을 먼저 잡으므로 이 교착이 생기지 않아야 합니다. 이후 단계에서 확인합니다.

## 실행

Docker가 필요합니다(Testcontainers가 MySQL을 띄웁니다).

```bash
./gradlew test
```

## 설계 메모

- 발급 방식은 `CouponIssuer` 인터페이스의 구현체(`@Service`)로 하나씩 추가합니다. 정합성 테스트는 등록된 구현체 전부에 같은 시나리오를 돌립니다
- 트랜잭션은 `TransactionTemplate`으로 엽니다. 유니크 위반 예외를 트랜잭션 밖에서 잡아 `ALREADY_ISSUED`로 바꾸기 위해서이고, 분산락(B)에서 "락 → 트랜잭션 → 커밋 → 해제" 순서를 코드로 드러내기에도 유리합니다

- 엔티티는 `data class`가 아닌 일반 class입니다. `equals/hashCode/toString`이 모든 필드를 쓰면 프록시·지연 로딩과 충돌합니다
- `kotlin-jpa`가 인자 없는 생성자를, `allOpen`이 `@Entity`·`@MappedSuperclass`·`@Embeddable`의 `final` 해제를 맡습니다
- `id`는 `Long? = null`로 두어 저장 전에는 값이 없음을 타입으로 드러냅니다
- 컴파일러 옵션 `-Xannotation-default-target=param-property`: 생성자 프로퍼티의 어노테이션을 파라미터와 필드 양쪽에 적용합니다(KT-73255)
