# commerce-lab-kotlin

2026-12-10 `coupon-issue-kotlin`에서 이름을 바꾸고 커머스 실습 레포로 넓혔다(GitHub 옛 URL은 리다이렉트). 같은 날 로컬 폴더·vault 폴더·vault 목차 이름도 바꿨다. 정산 설계 원본은 vault `2. study/1. 채용 대비 학습/⭐️ 학습계획.md`의 "2. ★★ 정산(DDD)" 절이다.

진행 상황·실측 결과·설계 결정의 원본은 Obsidian vault `~/vault/3. projects/commerce-lab-kotlin/`(입구 `⭐️ 커머스 실습 목차.md`, 주제별 문서 10개)다. 여기에는 다시 쓰지 않는다.

- `README.md`는 이력서·포트폴리오용 요약(요구사항·방식별 비교표·핵심 발견·API·실행)만 둔다(2026-12-08 436줄 → 94줄). 새 측정은 vault 주제 문서에 먼저 쓰고, README에는 비교표나 핵심 발견의 결론이 바뀔 때만 반영한다
- 아래 옛 작업 기록의 `README "절 이름"` 포인터는 같은 이름의 절을 vault 주제 문서로 옮겼다는 뜻이다(목차의 "한눈에 보기"에서 찾는다)

- 빌드·테스트: `JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew test` (Docker 필요, Testcontainers MySQL 8.4). 측정 재실행은 `--rerun-tasks`
- 모듈: `commerce-domain`(엔티티·규칙) · `commerce-application`(주문·아웃박스·릴레이·원장 유스케이스, 테스트 도구는 testFixtures) · `commerce-query`(관리자 정산 조회, QueryDSL. Q타입은 `commerce-domain`에서 KSP) · `commerce-api`(주문·관리자 조회 앱, MySQL만) · `commerce-batch`(자동확정·정산·지급 Job) · `labs/coupon-issue`(발급 비교 앱, Redis·Exposed는 여기만). 패키지는 `com.example.commerce.*`
- 새 발급 방식 = `IssueStrategy` 항목 + `CouponIssuer` 구현체(`@Service`) 추가 → `CouponIssueConsistencyTest`가 자동으로 돈다

## 작업 기록

### 2026-12-07 - A1(비관적 락)·A2(조건부 UPDATE) 추가
**변경 사항**
- PR #1(A0)을 로컬 재검증 후 머지, PR #2로 A1·A2 구현 (근거·수치는 README "결과"·"A2 중복 확인 위치")

**결정 사항**
- A2의 `exists`는 UPDATE 앞에 둔다(유니크 제약·롤백에만 의존). 대가: 동시 중복 요청은 전부 롤백 경로

**다음 작업**
- PR #2 머지 → B(Redisson 분산락): Boot 4 호환 확인
- 미확인: A0 데드락 원인(`SHOW ENGINE INNODB STATUS`), A1·A2 속도 비교

### 2026-12-07 - B(Redisson 분산락) 추가
**변경 사항**
- PR #3: B 정순서 + 트랜잭션 안에서 락을 잡는 잘못된 순서(`B_LOCK_INSIDE_TX`) (근거·수치는 README "결과"·"B 잘못된 순서")

**결정 사항**
- `redisson-spring-boot-starter` 4.8.0(Boot 4.1 대응), leaseTime 3초 고정(워치독 미사용, 만료는 unlock 전 감지), 잘못된 순서는 운영 코드의 전략으로 두고 brokenByDesign 단언

**다음 작업**
- C(Redis 원자 연산, Lua): DB 저장 실패 주입 시 Redis 수량 보상
- 미확인: B가 A1·A2보다 2~3배 느린 구간별 원인, A0 데드락 원인(`SHOW ENGINE INNODB STATUS`)

### 2026-12-07 - C(Redis Lua 원자 연산) 추가
**변경 사항**
- PR #3(B) 로컬 재검증 후 머지, C 브랜치에서 Lua 발급 + DB 저장 실패 시 Redis 보상 구현 (근거·수치는 README "결과"·"C Redis 자료구조"·"C 보상")

**결정 사항**
- Redis는 발급 사용자 Set 하나 + SCARD(재고 카운터 없음), 총수량은 ARGV로 넘기고 앱 메모리에 캐시
- Lua 실행은 `StringRedisTemplate` + `RedisScript`(의존성 추가 없음), 실패 주입은 `CouponIssueWriter` 인터페이스 + 테스트에서 직접 만든 C 인스턴스
- 보상 테스트는 "100장 다 채움"이 아니라 "Redis·발급 행·issued_count·ISSUED 수 일치"를 단언(돌려받은 자리가 다시 팔리는지는 타이밍 의존, 실측 99 회차 있음)

**다음 작업**
- C PR 머지 → 12/13 컨트롤러·sealed class 결과 타입
- 미확인: C·B 속도 차이의 구간별 원인, A0 데드락 원인(`SHOW ENGINE INNODB STATUS`)

### 2026-12-08 - 발급 API·sealed 결과 타입·방식별 비교표
**변경 사항**
- `IssueResult`를 sealed interface(`Issued(id)`·`SoldOut`·`AlreadyIssued`·`CouponNotFound`)로, `POST /coupons/{id}/issues` 컨트롤러 추가, README "방식별 비교"·"발급 API" (근거·수치는 README)

**결정 사항**
- 쿠폰 없음은 예외가 아니라 결과 갈래, HTTP는 201 / 409 + code / 404, 방식은 `coupon.issue.strategy` 설정(기본 C)
- 테스트는 `@WebMvcTest` + MockK 빈(springmockk 미사용)과 `@SpringBootTest` 통합 둘 다. Boot 4는 `spring-boot-starter-webmvc-test` 필요

**다음 작업**
- PR #5 머지(사용자 판단) → 12/14 예비일
- 12/14 예비일: 포트폴리오 원재료 갱신, 지마켓 "선착순 쿠폰 10만 장" 답을 실측으로
- 미확인: C·B 속도 차이 구간별 원인, A0 데드락 원인(`SHOW ENGINE INNODB STATUS`), Redis 장애 시 동작(비교표는 설계 분석)

### 2026-12-08 - 단계 2: A2 Exposed·코루틴 러너
**변경 사항**
- `A2_EXPOSED_CONDITIONAL_UPDATE`(Exposed 1.6.1 DSL), 정합성 테스트를 `RequestRunner`(스레드풀·코루틴) 두 러너로 실행 (근거·수치는 README "A2 Exposed"·"코루틴 러너")

**결정 사항**
- Exposed는 starter 대신 `spring7-transaction`만, 전용 매니저·템플릿을 `ExposedTransactions`로 감싼다(빈으로 노출하면 JPA 트랜잭션 자동 구성이 빠짐)
- 러너는 둘 다 정합성 테스트에 적용, 비교표 처리 시간 기준은 스레드풀. 보상 테스트는 스레드풀만

**다음 작업**
- PR 머지(사용자 판단) → 계획 노트 단계 2의 남은 항목(사고 전환 6~8절 읽기, 당근 "Kotlin 안 써 봤는데" 답 초안)
- 미확인: Hikari 풀 대기 수, 러너 간 속도 차이(워밍업과 분리 안 됨), C·B 속도 차이 구간별 원인, A0 데드락 원인

### 2026-12-08 - 미확인 측정: A0 데드락 원인·B·C 구간별 시간
**변경 사항**
- 측정 스펙 `com.example.coupon.measure`(`-Pmeasure`일 때만 실행): A0 데드락 덤프 전수 분류, B·C 구간별 시간 (근거·수치는 README "A0에서 만난 함정"·"B·C 구간별 시간")

**결정 사항**
- 데드락은 STATUS 한 건 대신 `innodb_print_all_deadlocks` + `log_error_verbosity=3`으로 전수 집계, 구간은 운영 코드 대신 테스트 전용 래퍼(JDK 프록시)로 잰다, 측정 스펙은 평소 테스트에서 제외

**다음 작업**
- PR 머지(사용자 판단) → 포트폴리오 원재료 A0(`2026-12-07-a`)·C(`2026-12-07-e`) 항목의 ⚠ 줄 갱신
- 미확인: C DB 쓰기 대기의 행 락·Hikari 풀 몫, 러너 간 속도 차이(워밍업과 섞임), Redis 장애 시 동작

### 2026-12-08 - C DB 쓰기 대기: 풀 대기·행 락 대기 분리
**변경 사항**
- 측정 스펙 `CWriteWaitMeasurement`(풀 10·32 두 스펙): C의 DB 쓰기를 풀 대기·서버 락 대기·서버 실행·나머지로 분리 (근거·수치는 README "C DB 쓰기 대기")

**결정 사항**
- 행 락은 performance_schema 문장 이력의 `LOCK_TIME`(`Innodb_row_lock_time` 증가분과 대조), 풀 대기는 Hikari 메트릭 트래커. 풀 32 대조군은 풀이 다 찬 뒤에 잰다

**다음 작업**
- PR 머지(사용자 판단) → 포트폴리오 원재료 `2026-12-07-e`의 "(행 락·풀 대기 몫은 나누지 않았다)" 갱신 → 단계 3 upbit(새 세션)
- 미확인: 러너 간 속도 차이(워밍업과 섞임), Redis 장애 시 동작, 행 락을 쥔 구간의 길이

### 2026-12-08 - 미확인 측정: Redis 장애·러너 비교·행 락 보유 구간
**변경 사항**
- 측정 스펙 `RedisFailureMeasurement`(Toxiproxy), `RunnerComparisonMeasurement`, `CWriteWaitMeasurement`에 행 락 보유 구간 (근거·수치는 README "Redis 장애"·"코루틴 러너"·"C DB 쓰기 대기")

**결정 사항**
- 장애는 Toxiproxy로 연결 끊김(프록시 off)·응답 없음(timeout 토식 0)을, 데이터 유실은 컨테이너 안 `FLUSHALL`로. Redisson은 기본 설정 그대로
- 러너 비교는 첫 주기 버림 + 주기마다 순서 회전 + 코루틴 32 대조군. 행 락 구간은 기존 쓰기 대기 스펙의 문장 이력에서 계산
- 장애 측정에서 드러난 B의 "커밋 뒤 락 해제 실패 → 실패 응답"과 C의 "유실 뒤 Set이 다시 안 참"은 운영 코드를 고치지 않고 기록만

**다음 작업**
- PR 머지(사용자 판단) → 포트폴리오 원재료 C·B 항목에 Redis 장애 실측 반영 여부 판단
- 미확인: C가 응답 없음에서 B보다 오래 기다린 이유, A2 Exposed만 코루틴 64에서 느린 이유, 풀 32에서 행 락 구간이 짧은 이유

### 2026-12-08 - Redis 장애 실측 뒤 B·C 수정
**변경 사항**
- B: 트랜잭션이 끝난 뒤 락 확인·해제 실패는 경고 로그만. C: DB가 매진·중복이라고 답하면 DB 발급 사용자로 Set을 다시 채우고 SoldOut·AlreadyIssued (근거·수치는 README "Redis 장애"의 "고친 뒤")

**결정 사항**
- B는 워치독 전환 대신 로그만(사용자 선택). C는 매진 표시 키 대신 DB에서 재구성(사용자 선택), Set은 지우지 않고 합집합으로 더한다(쓰는 중인 요청의 자리 보존)
- DB 매진 뒤에는 이미 받은 사용자도 UPDATE에서 막히므로 읽은 DB 사용자 목록으로 AlreadyIssued·SoldOut을 가린다
- PR #9 브랜치 위에 쌓음(전후 비교에 장애 측정 스펙이 필요)

**다음 작업**
- PR #9 → 이 PR 순서로 머지(사용자 판단) → 포트폴리오 원재료 B·C 항목 반영 여부 판단
- 미확인: 유실 뒤 재구성이 몇 번 돌았는지, 수량이 클 때 재구성 비용

### 2026-12-08 - C 재구성 비용 측정·쿠폰마다 하나만 돌리기
**변경 사항**
- 측정 스펙 `CResyncMeasurement`(재구성 횟수, 100~10만 장 단건·몰림), C는 응답을 사용자 한 명 존재 확인으로 정하고 전체 재구성은 쿠폰마다 하나만 (근거·수치는 README "C 재구성 비용")

**결정 사항**
- 단일화는 JVM 안(`ConcurrentHashMap` 키 집합, 기다리지 않음, Set이 총수량이면 건너뜀). Redis 키로 인스턴스 간까지 막는 방법과 Lua 인자 분할은 미룸(사용자 선택)
- 대가로 100장에서는 DB까지 내려가는 요청이 늘어 처리 시간이 조금 늘었고, 그대로 기록
- 포트폴리오 원재료는 새 항목 `2026-12-08-a` + `d`·`e`의 틀린 문장 정정(사용자 선택)

**다음 작업**
- PR 머지(사용자 판단)
- 미확인: 다운 중 빨리 실패시키기(타임아웃·서킷 브레이커), 인스턴스 여럿일 때 재구성 겹침, C가 응답 없음에서 B보다 오래 기다린 이유

### 2026-12-08 - README 축소, 상세는 vault로
**변경 사항**
- README를 요구사항·방식별 비교표·핵심 발견 6개·API·실행으로 줄이고, 진행 상황·회차별 수치·선택 기준 표·설계 메모는 vault `3. projects/coupon-issue-kotlin/`(목차 + 주제별 문서 6개)로 원문 그대로 옮김

**결정 사항**
- README 범위는 "비교표 + 핵심 발견", vault는 handsup처럼 목차 + 주제별 문서(사용자 선택). vault는 비공개라 README만 읽어도 이해되게 쓰고 vault 링크는 넣지 않음

**다음 작업**
- PR 머지(사용자 판단)
- 미확인 목록은 vault 목차 "미확인"이 원본

### 2026-12-08 - Redis 다운 때 빨리 실패하고 A2로 우회
**변경 사항**
- `RedisFallbackGuard`: Redis 호출(C 발급 Lua, B `tryLock`)만 Resilience4j 서킷으로 감싸고, 실패·서킷 열림·B 락 대기 초과면 A2로 발급. 타임아웃 500ms·재시도 0회. B 락 안 쓰기를 조건부 UPDATE로 (근거·수치는 vault "Redis 장애와 C 재구성" 3절)

**결정 사항**
- 타임아웃 축소 + 서킷, 503 거절 대신 A2 우회, 어노테이션 대신 코드로 Redis 호출만 감싸기, B·C 둘 다(사용자 선택). Resilience4j는 코어 모듈만(스타터·AOP 없음)
- B는 읽은 값 + 1 쓰기라 우회한 A2와 섞이면 초과 발급(100장에 206·208건 실측) → 조건부 UPDATE로 바꿈(사용자 선택). 대가로 B 1,000명 처리 2.0초대 → 2.3~2.5초
- B의 `tryLock` false(응답 없음 장애에서 약 3.6초 뒤)도 장애·경합을 구분하지 않고 A2로 우회(사용자 선택), 서킷 실패로는 세지 않음

**다음 작업**
- PR 머지(사용자 판단)
- 미확인: B 락 대기 요청이 다운 때 3.6초 걸리는 이유, 우회 중 DB 부하(규모 키워서), 서킷 half-open → closed 과정

### 2026-12-10 - 커머스 레포로 전환·정산 PR1(주문·쿠폰 안분·부분 환불)
**변경 사항**
- 레포 이름 `commerce-lab-kotlin`, Gradle 실행 단위 멀티모듈로 나누고 쿠폰 코드를 `com.example.commerce.coupon`으로 옮김(로직 변경 없음, labs 53개 그대로 통과)
- 판매자·카테고리·상품, 쿠폰 할인 조건(정액·정률 상한)·부담 주체, 주문 애그리거트, 주문·모의 결제·부분 환불·구매확정 API (근거·수치는 vault `7. 주문과 쿠폰 할인 안분 (정산 PR1) ★★★.md`)
- 레포·로컬 폴더·vault 폴더·목차 이름을 `commerce-lab-kotlin`·`⭐️ 커머스 실습 목차`로 바꿈. 아래 옛 작업 기록의 `coupon-issue-kotlin` 경로는 그때 이름이다

**결정 사항**
- 모듈은 실행 단위(사용자 선택), 상품은 최소 엔티티, 환불은 수량 단위 누적 비례, 장바구니 쿠폰은 플랫폼만 부담, 쿠폰은 발급분만 쓰고 주문 전체 환불 시 복원, 확정 뒤 환불 허용, 주문 행 비관적 락(전부 사용자 선택)
- 남은 원이 가장 큰 항목 금액을 넘으면 다음으로 큰 항목에 넘긴다(1원 항목 셋에 2원 할인 같은 경우)

**다음 작업**
- PR 머지(사용자 판단) → PR2 아웃박스·폴링 릴레이·정산 원장

### 2026-12-10 - 정산 PR2(아웃박스·폴링 릴레이·정산 원장)
**변경 사항**
- `Order`의 pay·refund·confirm이 이벤트를 돌려주고 `OrderService`가 같은 트랜잭션에서 `outbox_event`에 남김, `OutboxRelay`가 `settlement_ledger_entry`로 옮겨 씀 (근거·수치는 vault `8. 아웃박스와 정산 원장 (정산 PR2) ★★★.md`)

**결정 사항**
- 구매확정은 원장 `settleable_date` 칸을 한 번 채우는 방식, 확정 전에 전부 환불한 항목은 마지막 환불일에 0원으로 정산 가능, 아웃박스는 서비스가 명시 저장(`MANDATORY`), 릴레이는 `GET_LOCK` + 실패한 행에서 멈춤(전부 사용자 선택)
- 유니크는 `(event_id, order_item_id)`(결제 이벤트 하나가 항목마다 한 줄), 요율은 릴레이가 원장에 쓸 때 카테고리에서 복사, 환불은 판매 때 요율
- 테스트는 `commerce.outbox.relay.enabled=false`로 스케줄러를 끄고 `relayOnce()`를 직접 부른다(켜 두면 테스트 종료 때 `create-drop`과 겹쳐 오류 로그)

**다음 작업**
- PR 머지(사용자 판단) → PR3 `dailySettlementJob`·이월·대사 Step·자동확정 Job
- 미확인: 릴레이 처리량(행당 트랜잭션), 한 행이 계속 실패할 때 알림, 처리한 아웃박스 행 보관 기간

### 2026-12-10 - 정산 PR3(일 정산 Batch·이월·대사·자동확정·모의 지급)
**변경 사항**
- `commerce-application` 모듈로 `OrderService`·`OrderEventOutbox`·`OutboxRelay`·`SettlementLedgerRecorder`를 옮기고(패키지·내용 그대로), 테스트 도구 3개는 그 모듈의 testFixtures로
- `commerce-batch`: `purchaseAutoConfirmJob`·`dailySettlementJob`(판매자 chunk + 대사 Step)·`settlementPayoutJob`, 도메인 `Settlement`·`SellerCarryOver`·`BusinessCalendar`·`Order.confirmPending` (근거·수치는 vault `9. 일 정산 Batch와 이월·대사 (정산 PR3) ★★★.md`)

**결정 사항**
- 이월은 전용 테이블, 공용 유스케이스는 application 모듈, 공휴일은 코드 상수(2026~2027), 대사 불일치는 Step 실패, 모의 지급 Job까지, 실행은 Job 하나 돌리고 종료(전부 사용자 선택)
- 릴레이·원장 기록도 application으로(batch 테스트가 주문부터 정산까지 태우려고), 테스트 도구는 testFixtures(사용자 선택)
- Job 파라미터 날짜는 필수(기본값 없음). 같은 날짜를 다시 돌리려면 `run` 같은 식별 파라미터를 더한다
- 자동확정 기준은 `paid_at < (D − N + 1)일 0시`(끝 시각을 23:59:59.999…로 잡으면 DATETIME(6)에서 반올림될 수 있어 미만 비교)

**다음 작업**
- PR 머지(사용자 판단) → PR4 월별·판매자별 정산 집계 조회 API(QueryDSL 호환 스파이크부터)
- 미확인: 판매자 1만·원장 100만 건 처리 시간(PR5), 날짜를 거꾸로 돌렸을 때(D+1 뒤 D) 이월 순서, 공휴일 음력 날짜 공식 발표와 대조

### 2026-12-12 - 정산 PR4(월별 정산 집계 조회, QueryDSL)
**변경 사항**
- 스파이크: QueryDSL OpenFeign 포크 7.8.2 + KSP 2.3.15가 Boot 4.1.3·Hibernate 7에서 동작(Kotlin JDSL로 바꾸지 않음). 포크 BOM을 루트 `dependencyManagement`에, KSP는 `commerce-domain`에만
- 새 모듈 `commerce-query`: 판매자×월(정산 기준)·카테고리×월(원장 → 정산 → 카테고리) 집계, `commerce-api`에 `/admin/settlements/{sellers,categories}/monthly`. 원장에 `idx_ledger_settlement` (근거·수치는 vault `10. 월별 정산 집계 조회 (정산 PR4) ★★★.md`)

**결정 사항**
- 엔드포인트 둘, 월은 정산일 기준, 키셋 커서, 새 조회 모듈, 페이지는 판매자 단위 2단계(판매자 id 키셋 → 그 판매자들 GROUP BY)(전부 사용자 선택)
- 함수 `GROUP BY` 한 쿼리 키셋은 실측에서 첫 페이지 288~464ms(전체 스캔 + 임시 테이블), 2단계는 4~6ms라 2단계 유지
- QueryDSL 7.x는 `sum()` 대신 `sumLong()` 등. Kotest 6는 `--tests` 필터에서 실패해 모듈 테스트를 통째로 돌린다

**다음 작업**
- PR 머지(사용자 판단) → PR5 SQL 집계 대조 Job·100만 건 실측·파티셔닝
- 미확인: 카테고리×월 한 달 집계 비용(원장 100만/일 규모에서 월 요약 테이블 필요 여부), 편중된 분포에서 1단계 실행 계획

### 2026-12-15 - 정산 PR5 진행 중(SQL 대조 Job·파티셔닝·원장 100만 건 실측)
**변경 사항**
- `dailySettlementSqlJob`(이월까지 SQL 네 문장)·`dailySettlementPartitionedJob`(`ID_RANGE`·`LEDGER_COUNT`) 추가, 결과는 chunk Job과 행 단위로 같음
- 원장 인덱스 둘을 `idx_ledger_settlement_seller` 하나로 대체, 정산 Writer에 JDBC 배치 1000. 측정 스펙 `SettlementScaleMeasurement` (근거·수치는 vault `11. 일 정산 100만 건 실측과 SQL 대조·파티셔닝 (정산 PR5) ★★★.md`)

**결정 사항**
- SQL Job은 규칙 전부 SQL, 인덱스는 추가가 아니라 대체, Writer는 JDBC 배치 기본 + `commerce.batch.ledger-marking`(`ENTITY`·`BULK`) 설정 유지(전부 사용자 선택)
- chunk를 판매자 수로만 끊어 큰 판매자가 몰리면 메모리 상한이 없다(편중 시드에서 OOM). 운영 코드는 두고 측정 힙만 키움(사용자 선택)

**다음 작업**
- 한 달 3,100만 줄로 카테고리×월 조회를 재고 월 요약 테이블 필요 여부 판단(사용자 선택: 줄인 규모로 외삽하지 않음)
- 미확인: chunk가 클수록 느린 원인(100 → 1000에서 111.5 → 483.9초), 카테고리 하루 조회 24.8 → 49.2ms가 편차인지
- README의 정산 절은 PR5가 끝날 때 반영
