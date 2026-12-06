# coupon-issue-kotlin

진행 상황·실측 결과·설계 결정의 원본은 `README.md`("진행 상황", "결과", "A0에서 만난 함정", "A2 중복 확인 위치", "설계 메모")다. 여기에는 다시 쓰지 않는다.

- 빌드·테스트: `JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew test` (Docker 필요, Testcontainers MySQL 8.4). 측정 재실행은 `--rerun-tasks`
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
