# 2차 실험 결과: A2 vs B2

1차 결과는 폐기하지 않았다. `RESULTS.md`, `PROBE-FINDINGS.md` 그대로 보존한다.

## 브랜치

| | commit | 분기점 |
|---|---|---|
| 공통 베이스 | `2adab9d` *(rewrite 후: `d08cc16`)* | — |
| A2 | `exp/a2-pessimistic-lock` | 2adab9d |
| B2 | `exp/b2-conditional-update` | 2adab9d |

비교용 테스트(CorrectnessTest, CasRollbackTest, TradingBenchmarkTest,
BenchmarkSupport, TradingSliceTest) 5개 파일 **전부 byte-identical** 확인.


> **SHA 표기 안내**: 이 문서의 commit SHA 는 실험을 실제로 실행한 시점의 값(historical SHA)이다.
> 이후 author metadata rewrite 로 SHA 가 바뀌었으며, 대응 관계는 `COMMIT-REWRITE-MAP.md` 를 참조한다.
> 두 commit 의 tree 는 동일하다.

---

## A2 변경 사항

### A2-1. excludeOrderId 중복 조건 증명 후 제거
`ExcludeOrderIdRedundancyProbeTest` 3건 PASS로 증명하고 제거했다(추측 아님).

| 검증 | 결과 |
|---|---|
| BUY 신규 → candidate 는 SELL 만 | PASS (조회 결과에 자기 자신 없음) |
| SELL 신규 → candidate 는 BUY 만 | PASS |
| excludeOrderId 유무가 결과 집합을 바꾸는가 | **바꾸지 않음** → 논리적 중복 |

`excludeUserId` 는 같은 사용자의 반대 주문을 거르는 **별개 조건**이라 유지했다.

### A2-2. 실제 production SQL 기준 실행계획

측정 대상 SQL(Hibernate 생성물 그대로):
```sql
select o1_0.order_id,... from orders o1_0
 where o1_0.status in ('PENDING','PARTIAL') and o1_0.order_type=?
   and o1_0.stock_code=? and o1_0.price=? and o1_0.user_id<>? and o1_0.quantity>0
 order by o1_0.created_at,o1_0.order_id limit ? for update
```

**데이터 분포에 따라 결과가 갈렸다.**

(가) 20,000행 / 2종목 / 50가격 — A1·A2 **둘 다** idx_orders_matching 사용

| | key | rows examined | filesort | 시간 |
|---|---|---|---|---|
| A1 (id<> 있음) | idx_orders_matching | 400 | 있음 | 1.17ms |
| A2 (id<> 제거) | idx_orders_matching | 400 | 있음 | 1.09ms |

(나) **S3 실제 조건**(단일 종목·단일 가격 100행) — 여기서 갈렸다

| | key | rows |
|---|---|---|
| A1 (id<> 있음) | **PRIMARY** | 2 |
| A2 (id<> 제거) | FKh4x4bjhsmjrk2jqereojpnroc | 100 |

**결론: `order_id <>` 제거만으로는 idx_orders_matching 을 쓰게 만들지 못한다.**
S3 조건에서는 조건에 맞는 행이 전부(100/100) 매칭되어 선택도가 없고,
옵티마이저는 `EXPLAIN FORMAT=JSON` 기준 cost 10.50 인 FK 인덱스를 고른다.
1차 문서의 "id<> 가 PRIMARY 스캔의 원인"이라는 진단은 **부분적으로만 맞았다** —
그 조건이 PRIMARY 를 유도한 것은 사실이나, 제거해도 의도한 인덱스로 가지 않는다.

FORCE INDEX 는 probe 로만 사용했고 production 해결책으로 채택하지 않았다.

### A2-3. lock footprint

deadlock 이 99 → 97 로 거의 변하지 않았다. lock graph 를 다시 채집해 원인을 찾았다.

**A2 lock graph (SHOW ENGINE INNODB STATUS, root 권한으로 채집)**

| | Tx1 (34935) | Tx2 (34937) |
|---|---|---|
| 쿼리 | BUY 후보 `... for update` | SELL 후보 `... for update` |
| **HOLDS** | index **FK**(stock_code) | index **idx_orders_matching** |
| **WAITING** | index **idx_orders_matching** | index **FK**(stock_code) |
| row locks | 7 | 73 |

**A1과 다른 구조다.** A1은 PRIMARY 한 인덱스 안에서의 순환이었고,
A2는 **서로 다른 두 인덱스를 반대 순서로 잠그는** 교차 순환이다.

원인: `placeOrder()` 의 `orderRepository.save()` = INSERT 는 PK + 모든 세컨더리
인덱스(FK 2개 + idx_orders_matching)에 엔트리를 만들고 각각에 락을 남긴다.
이어지는 `FOR UPDATE` 가 어느 인덱스를 타느냐에 따라 락 획득 순서가 달라진다.
BUY 조회와 SELL 조회가 서로 다른 인덱스를 선택하면 순환이 성립한다.

**인과 검증 결과: 실행계획 개선 → lock footprint 축소 → deadlock 감소 라는
인과가 성립하지 않았다.** 실행계획을 바꿔도(PRIMARY→FK) deadlock 은 97건으로 남았다.
근본 원인은 인덱스 선택이 아니라 **"INSERT 한 테이블을 같은 트랜잭션에서
FOR UPDATE 로 스캔하는" 구조 자체**다.

---

## B2 변경 사항

### B2-1. CAS 충돌을 예외가 아닌 결과값으로
`TradeResult` enum 도입. 정상 경합과 비즈니스 오류를 의미상 분리했다.

| 값 | 성격 | 처리 |
|---|---|---|
| `EXECUTED` | 성공 | — |
| `CANDIDATE_CONSUMED` | **정상 경합** | 값 반환 → rollback-only 없음 → 다음 후보로 진행 |
| `INSUFFICIENT_BALANCE` | 비즈니스 오류 | 예외로 롤백, 매칭 중단 |
| `INSUFFICIENT_HOLDINGS` | 비즈니스 오류 | 예외로 롤백, 매칭 중단 |

### B2-2. READ_COMMITTED 를 이 트랜잭션에만 적용
`OrderService.placeOrder()` 에 `@Transactional(isolation = READ_COMMITTED)`.
MySQL 전역 격리수준은 변경하지 않았다.

**왜 이 트랜잭션에서 RC 가 필요한가**: 매칭은 "후보 읽기 → CAS 소비 시도 →
실패 시 다음 후보 재조회"의 반복이다. RR 에서는 일반 SELECT 가 트랜잭션 첫 읽기
시점의 스냅샷을 계속 써서 **이미 소비된 후보가 그대로 다시 나온다**
(`RepeatableReadSnapshotProbeTest` 실측). 매 SELECT 마다 새 스냅샷이 필요하다.

**애노테이션 방식 선택 근거**: `jakarta.transaction.Transactional` 에는
isolation 속성이 없다. `TransactionTemplate` 은 메서드 본문 전체를 콜백으로
감싸야 해 기존 구조 변경 폭이 크다. 선언적 애노테이션 교체가 최소 변경이다.

### B2-3. isolation 변경 부작용 검사

| # | 조회 | 위치 | 읽기 종류 | RC 전환 영향 |
|---|---|---|---|---|
| 1 | User | `placeOrder:44` findByUsername | consistent read | 없음 (1회만 읽는 마스터성 데이터) |
| 2 | Stocks | `placeOrder:48` findById | consistent read | 없음 (1회만 읽음) |
| 3 | Holdings 사전검증 | `placeOrder:54` findByUserAndStock | consistent read (락 없음) | 없음 (이미 TOCTOU 결함 존재, RR도 막지 못함 — backlog) |
| 4 | Holdings 체결 | `trade` findByUserAndStockWithPessimisticLock | **locking read** | 없음 (잠금 읽기는 격리수준 무관하게 최신 커밋을 읽음) |
| 5 | Accounts | `trade` findByUserWithPessimisticLock | **locking read** | 없음 (동일) |
| 6 | Matching candidate | `nextCandidate` | consistent read | **RC 가 필요한 지점** |

스냅샷 일관성을 필요로 하는 조회는 없었다. 기존 정합성 가정이 깨질 지점 없음.

### B2-4. CAS 우선 순서 재설계
```
candidate 조회 → Order CAS 로 상태 전이 권한 확보
  → 0건이면 CANDIDATE_CONSUMED 반환 → 최신 candidate 재조회
  → CAS 성공 시 Holdings/Account 잠금 및 자산 검증
  → 자산 변경 → Trade 저장
```
1차에서는 Holdings 검사가 CAS 보다 먼저라 재조회가 **한 번도 작동하지 않았다**.

### B2-5. Persistence Context 최소 전략
`flushAutomatically` 만 사용하고 **`clearAutomatically` 는 제거**했다.
1차 컨텍스트를 통째로 비우는 대신 `consume()` 에서 해당 인스턴스만 동기화한다
(local instance synchronization). C2/C3 PASS 로 검증됐다.

---

## 정확성 결과 C1~C3

| 테스트 | A2 | B2 |
|---|---|---|
| C1 중복 체결 (Trade=1, qty=1, holdings=9, SELL COMPLETED/0) | **PASS** | **PASS** |
| C1 실패 스레드 | **1건 (deadlock)** | **0건** |
| C2 PARTIAL 체인 (70→50→40→0, sum=100) | **PASS** | **PASS** |
| C3 자산 검증 실패 롤백 | **PASS** (IllegalStateException) | **PASS** (InsufficientAssetException) |

C3 에서 B2 는 CAS 로 SELL 을 COMPLETED/0 으로 전이시킨 뒤 예수금 부족으로 롤백했고,
주문이 PENDING/1 로 **원복**됨을 확인했다. CAS 변경이 트랜잭션 롤백으로 되돌아온다.

---

## 성능/경합 결과 S3

pool=120, 서로 다른 seller, 동일 테스트 데이터.

| N | 후보 | 체결/기대 | 체결률 | 성공 | deadlock | 총ms | 성공평균 | 성공p95 | 실패평균 | 실패p95 |
|---|---|---|---|---|---|---|---|---|---|---|
| 10 | A2 | 1/10 | 10% | 1 | **9** | 33 | 32 | 32 | 16 | 17 |
| 10 | **B2** | **10/10** | **100%** | 10 | **0** | 205 | 121 | 204 | – | – |
| 50 | A2 | 4/50 | 8% | 4 | **46** | 110 | 70 | 96 | 54 | 85 |
| 50 | **B2** | **50/50** | **100%** | 50 | **0** | 773 | 396 | 727 | – | – |
| 100 | A2 | 1/100 | 1% | 1 | **99** | 134 | 122 | 122 | 59 | 97 |
| 100 | **B2** | **100/100** | **100%** | 100 | **0** | 1220 | 648 | 1142 | – | – |

실패 유형 분포: A2 는 전부 `deadlock(1213)`. B2 는 실패 없음.

### DB query 수 (delta)

| N | 후보 | lock_waits | select | update | insert | rollback |
|---|---|---|---|---|---|---|
| 100 | A2 | 263 | 410 | 5 | 102 | **100** |
| 100 | B2 | 212 | 1140 | 912 | 300 | **1** |

B2 는 쿼리 수가 많다(재조회 루프가 실제로 도는 증거). A2 는 쿼리가 적은데
**롤백이 100건** — 대부분 deadlock 으로 죽어 후속 작업에 도달하지 못했기 때문이다.

## S4 교차 거래

| 후보 | 성공 | deadlock | lock_waits | rollback | 총ms |
|---|---|---|---|---|---|
| A2 | 1/40 | **39** | 90 | 40 | 65 |
| **B2** | **40/40** | **0** | 40 | 1 | 620 |

**deadlock 귀속 판정**: A2 에서만 39건이고 B2 는 0건이다. 따라서 이 deadlock 은
공통 Holdings/Accounts 락 순서 문제가 **아니라** A2 방식 자체(Order 에 대한
FOR UPDATE)에 귀속된다. lock graph 가 orders 테이블의 두 인덱스 간 순환을
보여주며, Holdings/Accounts 는 순환에 등장하지 않는다.

---

## A1→A2 / B1→B2 변화

| | 1차 (A1) | 2차 (A2) | 변화 |
|---|---|---|---|
| S3 N=100 체결률 | 1% | 1% | 없음 |
| S3 N=100 deadlock | 99 | 99 | 없음 |
| S4 deadlock | 39 | 39 | 없음 |
| lock 대상 인덱스 | PRIMARY 단일 | FK ↔ idx 교차 | 구조만 바뀜 |

**A2 변경은 deadlock 을 해결하지 못했다.** 실행계획은 바꿨지만 근본 원인이
인덱스 선택이 아니었다.

| | 1차 (B1) | 2차 (B2) | 변화 |
|---|---|---|---|
| S3 N=100 체결률 | 7% | **100%** | **+93%p** |
| S3 N=100 deadlock | 0 | 0 | 유지 |
| S4 성공 | 5/40 | **40/40** | **8배** |
| CAS 재조회 작동 | **한 번도 안 됨** | 정상 작동 | 해결 |
| rollback-only | 발생 | 없음 | 해결 |

**B2 변경은 세 결함(순서, 예외, 스냅샷)을 모두 해결했다.**
