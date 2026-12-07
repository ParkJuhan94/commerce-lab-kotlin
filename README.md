# coupon-issue-kotlin

선착순 쿠폰 발급의 동시성 제어 방식을 Kotlin + Spring Boot로 구현하고, 같은 정합성 테스트로 비교하는 개인 실습 레포입니다.

## 진행 상황

- [x] 프로젝트 뼈대: Boot 4.1.3 · Kotlin 2.3.21 · Gradle Kotlin DSL
- [x] `Coupon`·`CouponIssue` 엔티티, `(coupon_id, user_id)` 유니크 제약
- [x] Testcontainers MySQL 위에서 도는 Kotest 테스트
- [x] A0 동기화 없음: 정합성 테스트가 초과 발급을 잡는 것 확인
- [x] A1 비관적 락 / A2 조건부 UPDATE: 정합성 테스트 통과, A0의 데드락 사라짐
- [x] B Redisson 분산락: 정합성 테스트 통과. 트랜잭션 안에서 락을 잡는 잘못된 순서는 테스트가 잡아냄
- [x] C Redis 원자 연산(Lua): 정합성 테스트 통과. DB 저장 실패를 주입해도 Redis 보상으로 두 저장소의 발급 수가 같음
- [x] 발급 API: 결과를 sealed 타입(발급·매진·이미 발급·쿠폰 없음)으로 바꾸고 `when`으로 HTTP 응답에 매핑, 방식별 비교표
- [x] A2를 Exposed DSL로 다시 구현: 같은 정합성 테스트 통과
- [x] 정합성 테스트를 스레드풀·코루틴 두 러너로 각각 실행: 실제 최대 동시 실행 수 측정

## 요구사항

정해진 수량, 1인 1매, 매진 시 종료. 모든 방식에 같은 테스트를 적용합니다.

- 수량 100장 쿠폰에 서로 다른 사용자 1,000명이 동시에 요청 → 발급 행 정확히 100개
- 같은 사용자가 10번 동시에 요청 → 정확히 1장

정합성을 보장하는 방식은 최종 상태뿐 아니라 요청별 결과까지 단언합니다(1,000명이면 `ISSUED` 100 + `SOLD_OUT` 900, 같은 사용자면 `ISSUED` 1 + `ALREADY_ISSUED` 9, 예외 0건). 데이터는 맞아도 사용자에게 500을 돌려주는 구현을 걸러내기 위해서입니다.

## 결과

32스레드, HikariCP 기본 풀 10, MySQL 8.4(Testcontainers), 로컬 M 시리즈 Mac 기준입니다.

| 방식 | 100장 / 1,000명 | 같은 사용자 10번 | 비고 |
|---|---|---|---|
| A0 동기화 없음 | 발급 행 167~195, `issued_count` 75~84, 데드락 805~833건 | 1장, 데드락 6~9건 | 초과 발급 + lost update + 데드락 |
| A1 비관적 락 | 발급 행 100, `issued_count` 100, `ISSUED` 100 + `SOLD_OUT` 900 | 1장, `ALREADY_ISSUED` 9 | 예외 0건. 9건 모두 락 안의 중복 확인에서 걸러짐 |
| A2 조건부 UPDATE | 발급 행 100, `issued_count` 100, `ISSUED` 100 + `SOLD_OUT` 900 | 1장, `ALREADY_ISSUED` 9 | 예외 0건. 9건 모두 유니크 위반 → 롤백으로 걸러짐 |
| A2 Exposed DSL | 발급 행 100, `issued_count` 100, `ISSUED` 100 + `SOLD_OUT` 900 | 1장, `ALREADY_ISSUED` 9 | A2와 같음. 아래 "A2 Exposed" 참고 |
| B Redisson 분산락 | 발급 행 100, `issued_count` 100, `ISSUED` 100 + `SOLD_OUT` 900 | 1장, `ALREADY_ISSUED` 9 | 예외 0건. 9건 모두 락 안의 중복 확인에서 걸러짐 |
| B 잘못된 순서 (락을 트랜잭션 안에서) | 발급 행 199~200, `issued_count` 100 | 1장, `ALREADY_ISSUED` 9 | 예외 0건이라 결과 분포만 보면 정상처럼 보임. 초과 발급 + lost update |
| C Redis 원자 연산 (Lua) | 발급 행 100, `issued_count` 100, `ISSUED` 100 + `SOLD_OUT` 900 | 1장, `ALREADY_ISSUED` 9 | 예외 0건. 9건 모두 Lua 스크립트에서 걸러져 DB에 닿지 않음 |

A1·A2·B는 각각 3회 실행 모두 같은 결과였습니다. 1,000명 소요 시간은 A1 754~1,149ms, A2 743~1,279ms로 실행마다 흔들려 이 규모에서는 두 방식의 속도 차이를 말할 수 없습니다. B는 2,082~3,221ms로 3회 모두 A1·A2보다 2~3배 느렸습니다. 매진 뒤의 900건도 전부 Redis 락을 거쳐 한 줄로 서고, 요청마다 락 획득·해제의 Redis 왕복이 더해지기 때문으로 보입니다(구간별 시간은 재지 않았습니다). "같은 사용자 10번"의 걸러진 경로는 Hibernate `Duplicate entry` 경고 수로 확인했습니다(A1 0건, A2 9건, B 0건, B 잘못된 순서 1건).

C는 1,000명이 201~226ms였고, 같은 실행끼리 비교하면 3회 모두 A1·A2보다 3배 이상, B보다 9배 이상 빨랐습니다(같은 실행의 A1 884~2,647ms, A2 777~2,114ms, B 2,027~3,818ms. 1회차는 Docker를 다시 띄운 직후라 A1·A2·B가 평소보다 느렸습니다). 매진 뒤 900건과 중복 요청이 Redis 스크립트 한 번으로 끝나고 DB에는 발급 100건만 쓰기 때문으로 보입니다(구간별 시간은 재지 않았습니다).

### 방식별 비교

처리 시간은 발급 API 작업 브랜치에서 전체 테스트를 3회 실행한 값입니다(위 문단들의 수치와는 다른 실행입니다). "Redis 장애 시"는 실측하지 않은 설계상 분석입니다.

| 방식 | 정합성 | 1,000명 처리 시간 | 요청 하나의 DB 작업 (발급 / 매진·중복) | Redis 장애 시 (미실측) | 복잡도 |
|---|---|---|---|---|---|
| A0 동기화 없음 | 초과 발급 + lost update + 데드락 | 1,082~1,327ms (요청의 80% 이상이 데드락) | 4 / 2 | 영향 없음(Redis 안 씀) | 낮음. 하지만 틀립니다 |
| A1 비관적 락 | 보장 | 780~1,011ms | 4 / 2. 매진 뒤에도 모든 요청이 쿠폰 행 락 줄에 서고, 기다리는 동안 커넥션을 쥡니다 | 영향 없음 | 낮음. 조회 쿼리에 락 힌트 하나 |
| A2 조건부 UPDATE | 보장 | 761~835ms | 3 / 매진 3·중복 1. 행 락은 UPDATE 순간에만 잡습니다. 동시 중복은 롤백 경로입니다 | 영향 없음 | 낮음. 영향 행 0이 매진과 쿠폰 없음을 구분하지 못해 확인 쿼리가 하나 더 필요합니다 |
| B Redisson 분산락 | 보장 | 2,002~2,056ms | 4 / 2. 락을 기다리는 동안에는 커넥션을 쥐지 않습니다. 요청마다 Redis 락 획득·해제 왕복이 더해집니다 | 락을 못 잡으면 모든 요청이 실패합니다. 락이 유실되면(페일오버 등) 수량을 지키는 장치가 락뿐이라 초과 발급이 가능합니다. 1인 1매는 유니크 제약이 지킵니다 | 중간. 락 → 트랜잭션 → 커밋 → 해제 순서와 leaseTime 만료를 직접 관리합니다 |
| B 잘못된 순서 | 초과 발급 + lost update (예외 0건) | 1,160~1,256ms | B와 같습니다 | B와 같습니다 | B와 같은데 틀립니다 |
| C Redis 원자 연산 | 보장 (DB 저장 실패 시 보상) | 211~258ms | 2 / 0. 매진·중복 요청은 DB에 닿지 않습니다 | 스크립트가 실패하면 모든 요청이 실패합니다. 데이터가 유실되면 DB의 조건부 UPDATE와 유니크 제약이 초과·중복을 막지만, 그 요청은 예외로 끝납니다("C 보상" 표) | 높음. Lua 스크립트, 두 저장소 사이의 보상과 어긋나는 경우를 함께 관리합니다 |

- DB 작업 수는 코드 기준입니다(A1: `SELECT ... FOR UPDATE`·`exists`·UPDATE·INSERT, A2: `exists`·조건부 UPDATE·INSERT 또는 매진 시 쿠폰 존재 확인, C: 조건부 UPDATE·INSERT). C는 쿠폰마다 처음 한 번 총수량을 읽는 조회가 더해집니다
- A1과 A2는 이번 3회에서도 서로 범위가 겹쳐 이 규모에서는 속도 차이를 말할 수 없습니다. 차이는 매진 뒤의 요청이 행 락 줄에 서는지(A1) 아닌지(A2)라, 매진 뒤 트래픽이 많을수록 벌어질 것으로 봅니다(미실측)
- 단일 DB로 충분하면 A2가 가장 단순합니다. C는 매진 뒤 트래픽과 중복 요청을 DB 앞에서 걸러 DB 부하를 줄이는 대신, Redis 장애가 곧 발급 장애가 되고 보상 코드를 떠안습니다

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

### C Redis 자료구조: Set 하나 + SCARD를 택한 기준

C는 1인 1매 확인, 수량 확인, 기록을 Lua 스크립트 하나(`scripts/issue-coupon.lua`)로 실행합니다. Redis는 스크립트를 하나씩 실행하므로 확인과 기록 사이에 다른 요청이 끼어들 수 없습니다. Redis에 무엇을 둘지 두 가지 선택지가 있었습니다.

| 기준 | 발급 사용자 Set 하나 + SCARD (선택) | 재고 카운터(DECR) + 발급 사용자 Set |
|---|---|---|
| 키 | 쿠폰마다 1개(`coupon:issued-users:{id}`) | 쿠폰마다 2개 |
| 초기화 | 필요 없음. 빈 Set의 SCARD가 0입니다 | 발급 시작 전에 재고 키를 채워야 합니다(`SET NX` 등). 빠뜨리거나 두 번 채우면 수량이 틀어집니다 |
| 총수량 | 요청마다 ARGV로 넘깁니다. 바뀌지 않는 값이라 앱에서 쿠폰별로 한 번만 DB에서 읽어 캐시합니다 | 초기화할 때 한 번만 넣습니다 |
| 보상 | `SREM` 한 번 | `INCR`와 `SREM` 두 번. 원자적으로 하려면 보상도 스크립트로 만들어야 합니다 |
| 어긋날 수 있는 지점 | 발급 수가 곧 Set 크기라 수량과 사용자 기록이 어긋날 수 없습니다 | 카운터와 Set이 따로라, 한쪽만 되돌리면 어긋납니다 |
| 설명하기 | "재고 차감"보다 덜 익숙합니다 | 흔히 보는 재고 차감 모델이라 익숙합니다 |

Set 하나를 택했습니다. 상태가 하나뿐이라 초기화와 보상에서 틀릴 곳이 없기 때문입니다. 대가는 총수량을 매 요청 넘겨야 한다는 점인데, 총수량은 바뀌지 않는 값(`val`)이라 앱 메모리 캐시로 충분합니다. 쿠폰 수량이 수십만 장이면 Set이 그만큼 커지지만, 1인 1매를 확인하려면 어느 쪽이든 발급 사용자 Set이 필요하므로 차이가 아닙니다. 총수량을 발급 중에 바꿀 수 있게 되면 그때 카운터 방식을 다시 검토합니다.

### C 보상: Redis에 기록한 뒤 DB 저장이 실패하면

Redis와 DB는 한 트랜잭션으로 묶이지 않습니다. Lua 스크립트가 Set에 사용자를 넣은 뒤 DB 저장(발급 행 INSERT + `issued_count` 증가)이 실패하면, Set에서 그 사용자를 지워(`SREM`) 자리와 재시도 기회를 함께 돌려줍니다. 지우지 않으면 그 사용자는 받지도 못한 쿠폰 때문에 `ALREADY_ISSUED`를 받고, 쿠폰은 한 장 덜 팔립니다.

테스트(`CouponIssueCompensationTest`)는 DB에 다 쓴 뒤 커밋 직전에 실패를 주입해 롤백 경로까지 실제로 태웁니다.

- 순차: 첫 저장을 실패시키면 Redis·DB 모두 0으로 돌아가고, 같은 사용자가 다시 요청하면 `ISSUED`, 수량 3장이 정확히 찹니다
- 동시 1,000명, 10번째 저장마다 실패: 3회 모두 실패 11건, Redis 발급 수·발급 행·`issued_count`·`ISSUED` 응답 수가 모두 같았습니다(100, 100, 99)
- 99가 나온 회차는 마지막 실패의 보상이 끝나기 전에 남은 요청이 모두 `SOLD_OUT`으로 돌아가, 돌려받은 자리를 쓸 요청이 없었던 경우입니다. 그래서 테스트는 "100장을 다 채운다"가 아니라 "초과 발급 없이 네 값이 같다"를 단언합니다. 선착순에서 보상은 자리를 돌려줄 뿐, 그 자리가 다시 팔린다는 보장은 하지 않습니다

보상으로 막지 못하는 경우와 그때 어긋나는 방향입니다. 다루지 않고 기록만 해 둡니다.

| 경우 | 결과 | 어긋나는 방향 |
|---|---|---|
| 보상(`SREM`)까지 실패하거나, Redis 기록 뒤 앱이 죽음 | Redis에만 자리가 남습니다 | 덜 발급됩니다. 초과 발급은 아닙니다 |
| DB 커밋은 됐는데 응답이 실패로 와서 보상이 자리를 지움 | Redis가 DB보다 1 적습니다 | 다음 요청이 Redis를 통과해도 DB의 조건부 UPDATE(`issued_count < total_quantity`)가 막아 예외로 끝납니다. 초과 발급은 막지만 그 요청은 실패합니다 |
| Redis 데이터 유실 | Set이 비어 처음부터 다시 셉니다 | DB의 조건부 UPDATE와 유니크 제약이 초과·중복을 막습니다. DB에서 Set을 다시 채우는 복구는 만들지 않았습니다 |

정리하면, Redis는 앞단에서 빠르게 거르는 역할이고 수량·1인 1매의 마지막 방어선은 여전히 DB입니다. 그래서 DB 저장은 A2와 같은 조건부 UPDATE를 INSERT보다 먼저 실행합니다.

### A2 Exposed: 같은 조건부 UPDATE를 JPA 없이

A2와 쿼리 순서·중복 확인 위치를 똑같이 두고 Exposed DSL(1.6.1)로만 다시 썼습니다. 두 러너 × 3회 모두 정합성 테스트를 통과했습니다(1,000명 `ISSUED` 100 + `SOLD_OUT` 900, 같은 사용자 `ISSUED` 1 + `ALREADY_ISSUED` 9, 예외 0건).

| | A2 (JPA) | A2 Exposed |
|---|---|---|
| 조건부 UPDATE | JPQL 문자열(`@Query`) | 타입이 있는 코드(`CouponTable.update({ ... issuedCount less totalQuantity }) { it[issuedCount] = issuedCount + 1 }`) |
| INSERT가 나가는 시점 | `saveAndFlush`의 flush 때 | 호출한 줄에서 바로. 영속성 컨텍스트·더티 체킹이 없습니다 |
| 쿠폰 FK | `getReferenceById` 프록시 | FK 값(`coupon_id`)만 넣습니다 |
| 유니크 위반 | Spring이 `DataIntegrityViolationException`으로 변환 | 변환 없이 `ExposedSQLException`. MySQL 오류 코드 1062로 판별합니다 |
| 스키마 | 엔티티가 소유(DDL 생성) | 같은 테이블을 매핑만 합니다. 제약은 선언하지 않습니다 |
| 1,000명 처리 시간 (스레드풀, 3회) | 809~1,131ms | 786~890ms |

처리 시간은 범위가 겹쳐 이 규모에서는 차이를 말할 수 없습니다. 쿼리 수가 같으니(`exists`·조건부 UPDATE·INSERT) 차이가 난다면 Hibernate 자체의 오버헤드일 텐데, 구간별로 재지는 않았습니다.

만난 함정 두 가지입니다.

- 트랜잭션 매니저 공존: Exposed의 `SpringTransactionManager`나 그것으로 만든 `TransactionTemplate`을 빈으로 등록하면, Boot의 JPA 트랜잭션 매니저·`TransactionTemplate` 자동 구성이 `@ConditionalOnMissingBean`으로 빠져 기존 방식(A1·A2·B·C)의 트랜잭션까지 Exposed 쪽으로 바뀝니다. 그래서 전용 매니저와 템플릿을 자체 타입 `ExposedTransactions`로 감싸 등록했습니다. 같은 DataSource(HikariCP 풀)를 씁니다
- checked 예외 감싸기: 처음 실행에서 같은 사용자 10번이 `ALREADY_ISSUED` 대신 `UndeclaredThrowableException` 9건으로 끝났습니다. `ExposedSQLException`은 `SQLException`을 상속한 Java checked 예외라, `TransactionTemplate`이 롤백한 뒤 `UndeclaredThrowableException`으로 감싸 던집니다. Kotlin에는 checked 예외가 없어 컴파일러가 알려 주지 않고, JPA에서는 Spring이 런타임 예외로 변환해 줘서 드러나지 않던 차이입니다. `ExposedTransactions.execute`에서 원래 예외를 꺼내 던지게 고쳤습니다

### 코루틴 러너: "1,000명 동시"는 실제로 몇 개 동시인가

정합성 테스트를 두 러너로 각각 돌립니다(`RequestRunner`). 스레드풀 러너는 기존대로 32스레드, 코루틴 러너는 요청마다 `launch(Dispatchers.IO)` 하나씩 1,000개를 띄우고 모두 출발선에 모인 뒤 한 번에 풉니다. 발급 호출이 같은 순간에 몇 개 실행 중이었는지(`maxInFlight`)를 함께 셉니다.

- 코루틴 1,000개를 띄워도 최대 동시 실행은 3회 모두 64였습니다(스레드풀은 32). 발급 호출이 블로킹(JDBC·Redis)이라 코루틴이 스레드를 쥔 채 실행되고, `Dispatchers.IO`의 기본 병렬도가 64(코어 수가 64보다 적으면 64)이기 때문입니다. 출발선에서 기다리는 동안은 suspend라 스레드를 쥐지 않습니다
- 그 64개도 DB에는 동시에 닿지 않습니다. HikariCP 기본 풀이 10이라, DB 작업을 하는 방식은 커넥션을 얻은 10개만 동시에 쿼리를 보내고 나머지는 커넥션을 기다립니다(풀 대기 수는 재지 않았습니다). 앱에서 "동시 1,000"은 실제로는 64 → 10으로 좁혀집니다
- 결과는 두 러너가 같았습니다: 정합성을 보장하는 방식은 모두 통과, A0과 B 잘못된 순서는 둘 다 깨짐

| 방식 | 스레드풀 (최대 동시 32) | 코루틴 (최대 동시 64) |
|---|---|---|
| A0 동기화 없음 | 발급 행 206~218, 데드락 782~794건, 1,228~1,367ms | 발급 행 149~163, 데드락 837~851건, 741~979ms |
| A1 비관적 락 | 909~1,019ms | 668~720ms |
| A2 조건부 UPDATE | 809~1,131ms | 695~886ms |
| A2 Exposed DSL | 786~890ms | 626~705ms |
| B Redisson 분산락 | 2,130~2,735ms | 1,776~2,257ms |
| B 잘못된 순서 | 발급 행 199~200, 1,273~2,117ms | 발급 행 200, 1,096~1,204ms |
| C Redis 원자 연산 | 179~271ms | 169~189ms |

코루틴 쪽이 대체로 빨랐지만 러너 때문이라고 말할 수 없습니다. 같은 JVM에서 스레드풀 테스트가 모두 먼저 돌고 코루틴 테스트가 뒤에 돌아, JIT·커넥션 풀 워밍업 효과와 섞여 있습니다. A0은 동시 실행이 늘자 데드락이 더 많아지고 발급 행이 줄었는데, 이것도 같은 이유로 3회만으로는 단정하지 않습니다.

## 발급 API

`POST /coupons/{couponId}/issues`, 본문 `{"userId": 1}`. 인증이 없는 실습이라 `userId`를 본문으로 받습니다.

| 발급 결과 (`IssueResult`) | 상태 코드 | 본문 |
|---|---|---|
| `Issued(couponIssueId)` | 201 | `{"code":"ISSUED","couponIssueId":42}` |
| `SoldOut` | 409 | `{"code":"SOLD_OUT"}` |
| `AlreadyIssued` | 409 | `{"code":"ALREADY_ISSUED"}` |
| `CouponNotFound` | 404 | `{"code":"COUPON_NOT_FOUND"}` |

API가 쓰는 발급 방식은 `coupon.issue.strategy` 설정(기본 `C_REDIS_LUA`)으로 고릅니다. 정합성 테스트는 이 설정과 무관하게 모든 방식을 돕니다.

## 실행

Docker가 필요합니다(Testcontainers가 MySQL과 Redis를 띄웁니다).

```bash
./gradlew test
```

## 설계 메모

- 발급 방식은 `CouponIssuer` 인터페이스의 구현체(`@Service`)로 하나씩 추가합니다. 정합성 테스트는 등록된 구현체 전부에 같은 시나리오를 돌립니다
- 트랜잭션은 `TransactionTemplate`으로 엽니다. 유니크 위반 예외를 트랜잭션 밖에서 잡아 `ALREADY_ISSUED`로 바꾸기 위해서이고, 분산락(B)에서 "락 → 트랜잭션 → 커밋 → 해제" 순서를 코드로 드러내기에도 유리합니다
- B의 락은 쿠폰마다 하나(`coupon:issue-lock:{id}`)입니다. 락을 기다리는 동안에는 트랜잭션도 DB 커넥션도 잡지 않습니다(A1은 `FOR UPDATE`를 기다리는 동안 커넥션을 쥡니다)
- C의 Lua 스크립트는 `StringRedisTemplate` + `RedisScript`로 실행합니다(EVALSHA 캐시 자동). 별도 의존성 없이, Redisson 스타터가 가져오는 `spring-boot-starter-data-redis`와 Redisson의 `RedisConnectionFactory`를 그대로 씁니다
- C의 DB 저장 단계는 `CouponIssueWriter` 인터페이스로 분리했습니다. 보상 테스트가 실패를 주입한 Writer로 C 인스턴스를 직접 만들 수 있게 하려는 것이고, 운영 코드에는 테스트용 분기가 없습니다
- Exposed는 starter(`exposed-spring-boot4-starter`) 대신 `spring7-transaction`만 씁니다. 전용 `SpringTransactionManager`와 `TransactionTemplate`을 자체 타입 `ExposedTransactions`로 감싸, Boot의 JPA 트랜잭션 자동 구성이 빠지지 않게 했습니다("A2 Exposed" 참고)
- 정합성 테스트는 스레드풀·코루틴 두 러너(`RequestRunner`)로 같은 시나리오를 돌립니다. 비교표 처리 시간의 기준은 스레드풀 러너이고, `CouponIssueCompensationTest`는 스레드풀 러너만 씁니다
- Redisson은 `redisson-spring-boot-starter` 4.8.0을 씁니다. Boot 4의 `DataRedisConnectionDetails`를 읽으므로 테스트에서는 Redis 컨테이너에 `@ServiceConnection(name = "redis")`만 붙이면 연결됩니다

- 발급 결과는 `sealed interface`입니다. 발급만 발급 ID를 담아 갈래마다 데이터가 달라 enum으로는 표현할 수 없고, 공유할 상태가 없어 sealed class가 아니라 interface로 두었습니다. 쿠폰이 없는 경우도 예외가 아니라 결과의 한 갈래라, 컨트롤러의 `when`이 이 경우를 빠뜨리면 컴파일 오류가 납니다
- 컨트롤러는 발급 방식을 요청 파라미터가 아니라 설정으로 고릅니다. 실험용 선택이 API 계약에 섞이지 않고, 일부러 틀리게 만든 방식(A0·B 잘못된 순서)을 바깥에서 호출할 수 없게 하려는 것입니다. 설정한 방식의 구현체가 없으면 기동할 때 실패합니다
- 컨트롤러 테스트는 둘로 나눴습니다. `@WebMvcTest` + MockK 목(springmockk 없이 `@TestConfiguration` 빈)으로 결과별 응답 매핑을, `@SpringBootTest` + MockMvc로 설정한 방식(C)의 실제 발급 경로를 확인합니다

- 엔티티는 `data class`가 아닌 일반 class입니다. `equals/hashCode/toString`이 모든 필드를 쓰면 프록시·지연 로딩과 충돌합니다
- `kotlin-jpa`가 인자 없는 생성자를, `allOpen`이 `@Entity`·`@MappedSuperclass`·`@Embeddable`의 `final` 해제를 맡습니다
- `id`는 `Long? = null`로 두어 저장 전에는 값이 없음을 타입으로 드러냅니다
- 컴파일러 옵션 `-Xannotation-default-target=param-property`: 생성자 프로퍼티의 어노테이션을 파라미터와 필드 양쪽에 적용합니다(KT-73255)
