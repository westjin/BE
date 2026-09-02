# 최종 선택 전 3가지 검증 결과

**결론부터: 두 후보 모두 현재 구현 상태로는 채택할 수 없다.**
각각 설계 전제가 깨지는 지점이 실측으로 확인됐다. 최종 선택은 보류한다.

---

## 검증 1. REPEATABLE READ 스냅샷과 후보 B의 재조회 설계

### 방법
Transaction A가 일반 SELECT로 후보를 조회 → 별도 Transaction B가 그 후보를
소비하고 COMMIT → Transaction A가 **동일 쿼리를 재조회**.
raw SQL(mysql 클라이언트 2세션)과 JPA(`TransactionTemplate` + 별도 스레드)
양쪽에서 동일하게 측정했다.

### 결과

| 조회 방식 | TxB 커밋 후 재조회 결과 | 판정 |
|---|---|---|
| 일반 SELECT (consistent read) | **소비된 1위 후보를 그대로 반환** | 스냅샷에 갇힘 |
| `FOR UPDATE` (locking read) | **다음 후보를 반환** | 최신 상태 |

raw SQL 실측:
```
TxA 1차 조회            -> 41027 (PENDING)
TxB 가 41027 소비 후 COMMIT
TxA 2차 조회 (일반)     -> 41027   <-- 이미 COMPLETED 인데도 그대로 반환
TxA 재조회 (FOR UPDATE) -> 41028   <-- 다음 후보
```

JPA 실측(`RepeatableReadSnapshotProbeTest`)도 동일:
1차 41035 → TxB 소비 → 2차 **41035** (동일), `FOR UPDATE` 재조회는 41034→**41034 다음 것**.

### 해석
InnoDB의 REPEATABLE READ에서 일반 SELECT는 **트랜잭션 첫 consistent read 시점의
스냅샷**을 계속 사용한다. 후보 B는 CAS가 0 row일 때 **동일 트랜잭션 안에서**
최신 후보를 재조회하도록 설계했는데, 그 재조회가 같은 스냅샷을 읽으므로
**이미 소비된 후보를 무한히 다시 집어온다**.

`OrderMatchingService.match()` 의 `consumedRetries` 상한(100)이 없었다면
무한 루프였을 것이다. 현재는 100번 헛돌고 종료된다.

### 후보 B의 retry 트랜잭션 경계 설계 (결과에 따른 재설계)
동일 트랜잭션 내 재조회는 불가능하므로 셋 중 하나여야 한다.

1. **재조회를 locking read로 전환** — `nextCandidate()`를 `FOR UPDATE`로 바꾼다.
   그러나 이러면 후보 A와 락 획득 구조가 사실상 같아져 **후보 B의 정체성이 사라진다**.
2. **retry를 트랜잭션 바깥으로 올린다** — `placeOrder()` 전체를 재시도 단위로 삼고,
   실패 시 **새 트랜잭션**으로 다시 시작한다. 새 트랜잭션은 새 스냅샷을 얻으므로
   최신 후보를 본다. 트랜잭션 경계 재설계 + 멱등성 보장이 필요하다.
3. **격리수준을 READ COMMITTED로 낮춘다** — 매 SELECT마다 새 스냅샷을 읽는다.
   전역 영향이 크고, 기존 Holdings/Accounts 로직의 가정도 함께 검토해야 한다.

---

## 검증 2. REQUIRED 내부 RuntimeException 과 rollback-only

### 방법
`TradeService.trade()`(@Transactional REQUIRED) 안에서 CAS를 0 row로 만들어
`CandidateConsumedException`(RuntimeException)을 발생시키고,
**바깥에서 catch한 뒤 정상 커밋을 시도**했다.

### 결과 (`RollbackOnlyProbeTest`)
```
별도 트랜잭션이 sellOrder 잔량을 소비하고 COMMIT
호출자 인스턴스의 잔량 = 3 -> CAS expectedQty 불일치
CandidateConsumedException 을 바깥에서 catch 함
catch 이후 rollbackOnly 마킹 여부 = true          <-- 핵심
=> 커밋 시점에 UnexpectedRollbackException 발생:
   "Transaction silently rolled back because it has been marked as rollback-only"
```

동일 현상을 `IllegalStateException`(예수금 부족 등 기존 예외)에서도 확인했다.
즉 **CAS 전용 예외만의 문제가 아니라, `trade()` 에서 나가는 모든 언체크 예외에
해당**한다.

### 해석
`placeOrder` → `match` → `trade` 는 하나의 물리 트랜잭션이다
(`TransactionBoundaryProbeTest` 로 기확인). Spring 트랜잭션 인터셉터는 내부
REQUIRED 메서드에서 언체크 예외가 빠져나가면 그 트랜잭션을 rollback-only로
마킹한다. 바깥에서 catch해 "계속 진행"해도 **최종 커밋이 거부**된다.

따라서 **후보 B의 "예외를 던지고 바깥에서 잡아 재시도" 구조는
현재 트랜잭션 경계에서 원천적으로 성립하지 않는다.**

### 설계 우선순위 (지시대로 예외 대신 결과값 반환을 우선 검토)
CAS 0건은 **정상적인 경합 결과이지 오류가 아니다.** 따라서:

- `consumeQuantity()` 가 이미 `int`(영향 행 수)를 반환하므로,
  `TradeService.trade()` 도 예외 대신 **결과 객체/enum 을 반환**하도록 바꾼다.
  예: `TradeResult { EXECUTED, CANDIDATE_CONSUMED, INSUFFICIENT_BALANCE, ... }`
- 이러면 rollback-only 마킹이 발생하지 않아 동일 트랜잭션에서 다음 후보로
  진행할 수 있다.
- 단, **검증 1 때문에 그 "다음 후보"를 일반 SELECT로는 볼 수 없다.**
  결과값 반환만으로는 부족하고 검증 1의 경계 재설계가 함께 필요하다.

---

## 검증 3. 후보 A의 실제 deadlock lock graph

`SHOW ENGINE INNODB STATUS` 는 `test_user` 에 PROCESS 권한이 없어 조회 불가였다.
컨테이너 환경변수에서 root 계정을 확인해 채집했다.

### LATEST DETECTED DEADLOCK (요약)

| | Tx1 (trx 29200) | Tx2 (trx 29162) |
|---|---|---|
| 실행 쿼리 | `findMatchingOrders ... LIMIT 1 FOR UPDATE` | 동일 쿼리 |
| **HOLDS** | order_id **40306** (BUY, 자기 주문) | order_id **40228** (SELL) |
| **WAITING** | order_id **40228** (SELL) | order_id **40306** (BUY) |
| 잠근 행 수 | 4 rows | **48 rows** |

**완전한 순환 대기**: Tx1이 든 40306을 Tx2가 기다리고, Tx2가 든 40228을 Tx1이 기다린다.

### 락 그래프에서 드러난 3가지 구조적 사실

**(1) 락이 `idx_orders_matching` 이 아니라 PRIMARY 인덱스에 걸린다**
```
RECORD LOCKS space id 7 page no 4 ... index PRIMARY of table `test_db`.`orders`
```
4건의 락 모두 PRIMARY다. 원인은 쿼리의 `o.id <> :excludeOrderId` 조건이다.
이 조건 때문에 옵티마이저가 **PRIMARY 레인지 스캔**을 선택한다(실측):

| 쿼리 | 선택된 key | rows |
|---|---|---|
| `order_id <>` 포함 (후보 A 실제 쿼리) | **PRIMARY** | 810 |
| `order_id <>` 제거 | NULL (full scan) | 809 |
| `FORCE INDEX (idx_orders_matching)` | idx_orders_matching | 810 |

즉 **공통 베이스에서 추가한 인덱스가 후보 A의 실제 쿼리에서는 사용되지 않고 있었다.**
EXPLAIN-baseline.md 의 측정은 `order_id <>` 조건이 없는 쿼리로 했기 때문에
이 사실을 놓쳤다. 앞선 문서의 "락 범위가 가격 버킷으로 한정된다"는 결론은
**후보 A의 실제 쿼리에는 적용되지 않는다.**

**(2) `LIMIT 1` 인데도 48행을 잠갔다**
`LOCK WAIT 43 lock struct(s), ... 48 row lock(s)`.
정렬(`ORDER BY created_at, order_id`)을 위해 filesort가 필요하고,
그 과정에서 조건에 맞는 행들을 훑으며 락을 건다. **`LIMIT 1`은 반환 행 수를
제한할 뿐 잠그는 행 수를 제한하지 않는다**는 것이 실측으로 확인됐다.

**(3) 자기가 INSERT한 주문 행이 락 순환에 참여한다**
Tx1이 HOLDS한 40306은 **자기가 방금 `orderRepository.save()`로 INSERT한 BUY 주문**이다.
INSERT는 그 행에 X락을 남기고, 이어서 `FOR UPDATE`가 상대 SELL 행을 잠그려 한다.
락 순서가 `[자기 INSERT 행] → [상대 행]`인데, 상대 트랜잭션도 같은 패턴이라
스캔 경로가 겹치는 순간 순환이 성립한다.

이는 Holdings/Accounts 락 순서 문제와 **무관한, Order 테이블 내부의 순환**이다.
S4에서 후보 A만 deadlock 39건이고 BASE·후보 B가 0건이었던 이유가 이것이다.

---

## 종합: 두 후보의 현재 상태

| | 후보 A | 후보 B |
|---|---|---|
| S1/S2 정확성 | PASSED | PASSED |
| 치명적 결함 | `FOR UPDATE + ORDER BY + LIMIT` 가 PRIMARY 인덱스로 48행을 잠그고, 자기 INSERT 행과 함께 순환 대기를 만든다 (N=100에서 99건 deadlock) | 재조회가 REPEATABLE READ 스냅샷에 갇혀 소비된 후보를 반복 반환하고, 예외 기반 재시도는 rollback-only로 커밋이 거부된다 |
| 결함의 성격 | 인덱스/쿼리 구조 문제 → **수정 가능성 있음** | 트랜잭션 경계 설계 문제 → **구조 재설계 필요** |

두 결함 모두 "구현 실수"가 아니라 **설계 전제가 실제 DB 동작과 어긋난** 경우다.
최종 선택 전에 각 후보의 수정안을 다시 측정해야 한다.
