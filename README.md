# coupon-issue-kotlin

선착순 쿠폰 발급의 동시성 제어 방식을 Kotlin + Spring Boot로 구현하고, 같은 정합성 테스트로 비교하는 개인 실습 레포입니다.

## 진행 상황

- [x] 프로젝트 뼈대: Boot 4.1.3 · Kotlin 2.3.21 · Gradle Kotlin DSL
- [x] `Coupon`·`CouponIssue` 엔티티, `(coupon_id, user_id)` 유니크 제약
- [x] Testcontainers MySQL 위에서 도는 Kotest 테스트
- [x] A0 동기화 없음: 정합성 테스트가 초과 발급을 잡는 것 확인
- [x] A1 비관적 락 / A2 조건부 UPDATE: 정합성 테스트 통과, A0의 데드락 사라짐
- [x] B Redisson 분산락: 정합성 테스트 통과. 트랜잭션 안에서 락을 잡는 잘못된 순서는 테스트가 잡아냄
- [ ] C Redis 원자 연산

## 요구사항

정해진 수량, 1인 1매, 매진 시 종료. 모든 방식에 같은 테스트를 적용합니다.

- 수량 100장 쿠폰에 서로 다른 사용자 1,000명이 동시에 요청 → 발급 행 정확히 100개
- 같은 사용자가 10번 동시에 요청 → 정확히 1장

정합성을 보장하는 방식은 최종 상태뿐 아니라 요청별 결과까지 단언합니다(1,000명이면 `ISSUED` 100 + `SOLD_OUT` 900, 같은 사용자면 `ISSUED` 1 + `ALREADY_ISSUED` 9, 예외 0건). 데이터는 맞아도 사용자에게 500을 돌려주는 구현을 걸러내기 위해서입니다.

## 결과

32스레드, HikariCP 기본 풀 10, MySQL 8.4(Testcontainers), 로컬 M 시리즈 Mac 기준입니다.

| 방식 | 100장 / 1,000명 | 같은 사용자 10번 | 비고 |
|---|---|---|---|
| A0 동기화 없음 | 발급 행 167~181, `issued_count` 75~81, 데드락 819~833건 | 1장, 데드락 6~9건 | 초과 발급 + lost update + 데드락 |
| A1 비관적 락 | 발급 행 100, `issued_count` 100, `ISSUED` 100 + `SOLD_OUT` 900 | 1장, `ALREADY_ISSUED` 9 | 예외 0건. 9건 모두 락 안의 중복 확인에서 걸러짐 |
| A2 조건부 UPDATE | 발급 행 100, `issued_count` 100, `ISSUED` 100 + `SOLD_OUT` 900 | 1장, `ALREADY_ISSUED` 9 | 예외 0건. 9건 모두 유니크 위반 → 롤백으로 걸러짐 |
| B Redisson 분산락 | 발급 행 100, `issued_count` 100, `ISSUED` 100 + `SOLD_OUT` 900 | 1장, `ALREADY_ISSUED` 9 | 예외 0건. 9건 모두 락 안의 중복 확인에서 걸러짐 |
| B 잘못된 순서 (락을 트랜잭션 안에서) | 발급 행 199~200, `issued_count` 100 | 1장, `ALREADY_ISSUED` 9 | 예외 0건이라 결과 분포만 보면 정상처럼 보임. 초과 발급 + lost update |

A1·A2·B는 각각 3회 실행 모두 같은 결과였습니다. 1,000명 소요 시간은 A1 754~1,149ms, A2 743~1,279ms로 실행마다 흔들려 이 규모에서는 두 방식의 속도 차이를 말할 수 없습니다. B는 2,082~3,221ms로 3회 모두 A1·A2보다 2~3배 느렸습니다. 매진 뒤의 900건도 전부 Redis 락을 거쳐 한 줄로 서고, 요청마다 락 획득·해제의 Redis 왕복이 더해지기 때문으로 보입니다(구간별 시간은 재지 않았습니다). "같은 사용자 10번"의 걸러진 경로는 Hibernate `Duplicate entry` 경고 수로 확인했습니다(A1 0건, A2 9건, B 0건, B 잘못된 순서 1건).

### A0에서 만난 함정: JPA flush 순서와 FK 락이 만든 데드락

동기화가 없으니 초과 발급과 lost update는 예상했지만, 요청의 80% 이상이 `Deadlock found when trying to get lock`으로 끝난 것은 예상 밖이었습니다.

- Hibernate는 flush할 때 INSERT를 UPDATE보다 먼저 실행합니다. 코드에서는 `coupon.increaseIssuedCount()`를 먼저 불렀어도 SQL은 `INSERT coupon_issue` → `UPDATE coupon` 순서로 나갑니다
- InnoDB는 `coupon_issue` INSERT의 FK 검사에서 부모 `coupon` 행에 S락을 잡습니다(추정, `SHOW ENGINE INNODB STATUS`로 미확인)
- 두 트랜잭션이 같은 `coupon` 행에 S락을 쥔 채 서로 UPDATE용 X락을 기다려 교착됩니다
- 그래서 같은 사용자의 중복 요청도 대부분 유니크 위반(`ALREADY_ISSUED`로 변환)까지 가지 못하고 데드락으로 끝났습니다(9건 중 8~9건)

A1(`SELECT ... FOR UPDATE`)과 A2(조건부 UPDATE 먼저)는 `coupon` 행의 X락을 먼저 잡으므로 이 교착이 생기지 않아야 합니다. 실제로 A1·A2에서는 데드락이 0건이었습니다. 같은 트랜잭션이 쥔 X락이 FK 검사에 필요한 S락을 포함하므로, A0의 원인 추정(FK S락 → UPDATE X락 대기)과도 맞는 결과입니다.

### A2 중복 확인 위치: UPDATE 앞에 두기로 한 기준

A2는 쿠폰 엔티티를 읽지 않고 `UPDATE ... WHERE issued_count < total_quantity` 한 문장으로 수량을 검사하고 올립니다. 1인 1매 확인(`exists` 조회)을 이 UPDATE의 앞과 뒤 중 어디에 둘지 선택지가 있었습니다. 어느 쪽이든 `(coupon_id, user_id)` 유니크 제약이 마지막 방어선이고, 중복 INSERT가 실패하면 트랜잭션이 롤백돼 올린 수량도 함께 취소됩니다.

| 기준 | UPDATE 앞 (선택) | UPDATE 뒤 |
|---|---|---|
| 정합성이 기대는 것 | 유니크 제약 + 롤백. DB가 보장하는 규칙만 씁니다 | 위와 같고, 추가로 REPEATABLE READ의 읽기 스냅샷이 UPDATE 이후에 만들어진다는 InnoDB 동작에 기댑니다 |
| 이미 받은 사용자가 매진 뒤 다시 요청 | `ALREADY_ISSUED` | `SOLD_OUT`(UPDATE가 먼저 실패) |
| 동시 중복 요청의 비용 | `exists`를 함께 통과하면 UPDATE → INSERT 실패 → 롤백까지 가며, 그동안 쿠폰 행 X락을 쥡니다 | 행 락 안에서 확인하므로 대부분 롤백 없이 끝납니다 |
| A0·A1과의 비교 | 순서가 같아 방식 차이가 락 하나로 좁혀집니다 | 순서가 달라집니다 |

UPDATE 앞을 택했습니다. 정합성이 격리 수준의 세부 동작이 아니라 유니크 제약과 롤백에만 기대고, 사용자에게 돌려주는 결과가 의미에 맞기 때문입니다. 대가는 실측에서 드러났습니다. 같은 사용자 10건이 동시에 몰리자 `exists`가 하나도 거르지 못하고 9건 모두 롤백 경로로 갔습니다(Hibernate `Duplicate entry` 경고 9건). 앞단 `exists`는 이미 커밋된 발급만 거르므로, 동시에 몰린 요청이 아니라 시간차를 둔 재요청에서만 효과가 있습니다. 같은 사용자의 동시 중복이 많아 쿠폰 행 락 경합이 문제가 되면, 그때 UPDATE 뒤로 옮기거나 B·C 단계처럼 DB 앞에서 거르는 방식을 검토합니다.

### B 잘못된 순서: 락을 커밋 전에 풀면 두 건씩 짝지어 새어 나간다

`@Transactional` 메서드 안에서 분산락을 잡고 푸는 흔한 구조를 `B_LOCK_INSIDE_TX`로 재현했습니다. 락은 `flush`까지 감싸지만, 커밋은 락을 푼 뒤에 일어납니다. 결과는 3회 모두 발급 행 199~200개에 `issued_count`는 정확히 100이었습니다. 흩어진 초과 발급이 아니라 "두 건마다 한 번씩 증가가 사라지는" 규칙적인 패턴입니다.

- 요청 1이 락 안에서 `issued_count = v + 1`을 flush하고 락을 풉니다. 아직 커밋 전입니다
- 요청 2가 바로 락을 잡고 쿠폰을 읽습니다. REPEATABLE READ의 일관된 읽기라 커밋 전인 요청 1의 값이 보이지 않아 `v`를 읽고, 매진 검사도 낡은 값으로 통과합니다
- 요청 2의 UPDATE는 요청 1이 쥔 행 X락에 막혀 기다리다가, 요청 1이 커밋한 뒤 `v + 1`로 덮어씁니다(lost update). 요청 2는 이 대기 때문에 락을 쥔 채 요청 1의 커밋을 기다리게 됩니다
- 그래서 요청 3이 락을 잡을 때는 요청 1은 커밋됐고 요청 2만 커밋 전입니다. 요청 3은 `v + 1`을 읽어 `v + 2`를 쓰고, 요청 4가 다시 낡은 `v + 1`을 읽습니다. 증가 한 번에 발급 두 건이 짝지어 나갑니다
- 이 설명은 "행 200개·증가 100번"이라는 결과와 맞아떨어지지만, 요청별 락 대기를 직접 관찰하지는 않았습니다

같은 사용자 10건에서도 같은 틈으로 중복 확인을 한 건이 통과해 유니크 위반이 1건 났습니다. 유니크 제약 덕분에 1인 1매는 지켜졌지만, 수량 쪽에는 이런 방어선이 없습니다.

눈여겨볼 점은 예외가 0건이라는 것입니다. 응답만 보면 `ISSUED` 200 + `SOLD_OUT` 800으로 정상처럼 보이고, 행 수와 `issued_count`를 함께 대조해야 드러납니다. 정합성 테스트가 최종 상태를 두 값 모두로 단언하는 이유입니다.

### B 락 점유 시간: 고정 leaseTime을 택한 기준

Redisson은 `leaseTime`을 생략하면 워치독이 락을 자동 연장합니다. 이 레포는 3초 고정값을 씁니다.

| 기준 | 고정 leaseTime (선택) | 워치독 |
|---|---|---|
| 앱이 멈추거나 죽으면 | 3초 뒤 반드시 풀립니다 | 프로세스가 죽으면 풀리지만, 살아서 멈춰 있으면(GC 정지 등) 계속 연장됩니다 |
| 처리가 leaseTime보다 길면 | 커밋 전에 락이 만료돼 위의 "잘못된 순서"와 같은 틈이 생깁니다 | 연장되므로 이 위험이 없습니다 |

고정값의 위험을 숨기지 않으려고, 커밋 뒤 `isHeldByCurrentThread`가 거짓이면(만료로 이미 풀렸으면) 예외를 던집니다. 실측에서 요청 하나의 처리는 수 ms라 3회 실행 중 만료는 0건이었습니다.

## 실행

Docker가 필요합니다(Testcontainers가 MySQL과 Redis를 띄웁니다).

```bash
./gradlew test
```

## 설계 메모

- 발급 방식은 `CouponIssuer` 인터페이스의 구현체(`@Service`)로 하나씩 추가합니다. 정합성 테스트는 등록된 구현체 전부에 같은 시나리오를 돌립니다
- 트랜잭션은 `TransactionTemplate`으로 엽니다. 유니크 위반 예외를 트랜잭션 밖에서 잡아 `ALREADY_ISSUED`로 바꾸기 위해서이고, 분산락(B)에서 "락 → 트랜잭션 → 커밋 → 해제" 순서를 코드로 드러내기에도 유리합니다
- B의 락은 쿠폰마다 하나(`coupon:issue-lock:{id}`)입니다. 락을 기다리는 동안에는 트랜잭션도 DB 커넥션도 잡지 않습니다(A1은 `FOR UPDATE`를 기다리는 동안 커넥션을 쥡니다)
- Redisson은 `redisson-spring-boot-starter` 4.8.0을 씁니다. Boot 4의 `DataRedisConnectionDetails`를 읽으므로 테스트에서는 Redis 컨테이너에 `@ServiceConnection(name = "redis")`만 붙이면 연결됩니다

- 엔티티는 `data class`가 아닌 일반 class입니다. `equals/hashCode/toString`이 모든 필드를 쓰면 프록시·지연 로딩과 충돌합니다
- `kotlin-jpa`가 인자 없는 생성자를, `allOpen`이 `@Entity`·`@MappedSuperclass`·`@Embeddable`의 `final` 해제를 맡습니다
- `id`는 `Long? = null`로 두어 저장 전에는 값이 없음을 타입으로 드러냅니다
- 컴파일러 옵션 `-Xannotation-default-target=param-property`: 생성자 프로퍼티의 어노테이션을 파라미터와 필드 양쪽에 적용합니다(KT-73255)
