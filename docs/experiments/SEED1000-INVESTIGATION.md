# seed-1000 자산 보존 위반 원인 조사

**production 코드는 수정하지 않았다. k6 도 실행하지 않았다.**
목적은 새 해결책을 만드는 것이 아니라 원인을 좁히는 것이다.

---

## 1. BASE vs B2 attribution

동일 seed 목록(1000~1019) × 500 ops × 8 workers, 동일 테스트 코드로 두 버전을 실행했다.
BASE 브랜치(`attrib/base-comparison`)는 CAS·READ_COMMITTED 가 **없는** 개선 전 상태다
(`consumeQuantity` 0건, `Isolation.READ_COMMITTED` 0건으로 확인).

| variant | 불변식 위반 | HOLDINGS_NOT_CONSERVED | BALANCE_NOT_CONSERVED | 실패 seed |
|---|---|---|---|---|
| **BASE** (대책 없음) | 40 / 37 / 39 (3회) | 20 / 17 / 20 | 20 / 20 / 19 | **20개 전부** |
| **B2-final** | 40 | 20 | 20 | **20개 전부** |

### 위반의 성격 차이 (동일 seed, ops=500, workers=8)

| | BASE | B2 |
|---|---|---|
| Trade 건수 | **139 ~ 240** | **17 ~ 22** |
| 체결 수량 합계 | 235 ~ 422 | 35 ~ 37 |
| Holdings 차이 | **-80 ~ +13** (양방향) | **+2 ~ +11** (한 방향) |
| 차이의 의미 | 음수 = 주식이 **늘어남**(복제) | 양수만 = 주식이 **줄어듦** |

### 귀속 결론

**이 결함은 B2 가 만든 것이 아니다. 개선 전 BASE 에도 존재했다.**

- BASE 는 20개 seed 전부에서 위반하며, 위반 규모가 B2 보다 훨씬 크다
- BASE 는 Holdings 가 **증가**하는 경우(-80)까지 있다. 이는 자산 복제이며
  중복 체결(1차 실험에서 확인된 결함)의 직접적 결과로 보인다
- B2 는 위반이 한 방향(감소)이고 규모가 작다

다만 **B2 가 이 결함을 해결하지도 못했다.** 위반 건수는 40 vs 39~40 으로 사실상 동일하다.
B2 는 중복 체결(자산 복제)은 막았으나 **자산 감소 경로는 막지 못했다.**

> 주의: 이전 최종 보고서에서 이 항목을 "Before N/A"로 기록했는데,
> 이번 측정으로 **BASE 에도 존재함이 확인**되었다. 보고서를 정정해야 한다.

---

## 2. Test harness(oracle) 검증

production 원인을 찾기 전에 oracle 자체를 검증했다.

| 검증 항목 | 방법 | 결과 |
|---|---|---|
| 모든 worker 완료 후 읽는가 | `CountDownLatch.await` → `shutdown` → `awaitTermination` → sleep | **OK** (단, `hist.add` 가 `countDown` 뒤에 있어 history 일부 유실 가능 — 불변식 검사에는 무영향) |
| 커밋 완료 후 읽는가 | 순차 실행(worker=1) 30 operation 재실행 | **위반 0** → 커밋 시점 문제 아님 |
| cleanUp 과 검사 시점 겹침 | seed 별로 검사 후 cleanUp | **겹치지 않음** |
| 초기 Holdings 총량 | `START_HOLDINGS(1000) × participants(4) = 4000` | **정확** |
| 초기 Account 총합 | `START_BALANCE × 4 = 400,000,000` | **정확** |
| replay 동일 순서 재현 | 동일 seed 로 `Random` 시퀀스 재생성 | **동일** (순차 실행이 결정론적으로 통과) |
| pending 주문 영향 | 주문 접수 시 예수금·보유 선차감 여부 확인 | **없음** (해당 코드는 주석 처리됨) → 보존 계산에 무영향 |
| 참가자 외 Holdings 혼입 | `ORACLE_FOREIGN_HOLDINGS` 검사 추가 | **위반 0** |
| 타 종목 Holdings 혼입 | `ORACLE_OTHER_STOCK_HOLDINGS` 검사 추가 | **위반 0** |

### 결정적 검증: 순차 실행
```
[oracle] seed-1000 순차 실행 (동일 30 operation, worker=1)
최초 파괴 op index = 없음
최종 holdings = 4000 (기대 4000)
최종 balance  = 400000000.00 (기대 400000000.00)
```

**동일한 operation 을 순차로 실행하면 자산이 완벽히 보존된다.**
→ oracle 은 정상이며, 위반은 **동시성 조건에서만** 발생한다.

---

## 3. seed-1000 축소 과정

delta-debugging 으로 실패를 유지하는 최소 집합을 찾았다.
실패를 유지하지 못하는 축소는 채택하지 않고 원본을 유지했다.

```
축소 경로: 30 -> 29 -> 28 -> ... -> 5 -> 4
최소 집합 크기: 4
최소 시퀀스: u2:SELL:2  u1:BUY:5  u0:BUY:5  u2:SELL:2
```

---

## 4. 최초 invariant 파괴 operation

30개 operation 을 2개씩 배치로 실행하고 **매 배치 직후** 자산 총량을 검사했다.

```
최초 파괴 배치 = op4~op5
  [op5:OK, op4:OK]  holdings=3998(기대 4000)  balanceDelta=+2000.00
최종: holdings delta -2, balance delta +2000.00
```

해당 operation:

| op | user | type | qty |
|---|---|---|---|
| 4 | **u2** | SELL | 2 |
| 5 | **u2** | BUY | 3 |

**두 operation 모두 성공(OK)했고 예외가 없었다.** 주식 2주가 사라지고
정확히 그 가치(2,000원)만큼 돈이 생겼다.

---

## 5. 최소 재현 시나리오와 trace

축소된 4-operation 을 barrier 동기화로 결정론적 재현을 시도했다.

```
시퀀스: u2:SELL:2, u1:BUY:5, u0:BUY:5, u2:SELL:2 (workers=2)
--- 실행 결과 ---
  op1[u1 BUY 5, 37ms] -> OK
  op2[u0 BUY 5, 17ms] -> OK
  op0[u2 SELL 2, 104ms] -> OK
  op3[u2 SELL 2, 49ms] -> OK
--- 자산 총량 ---
  holdings : 4000 -> 4000 (delta 0)
  balance  : 400000000.00 -> 400000000.00 (delta 0.00)
--- 사용자별 ---
  u1 holdings +2, balance -2000   (매수 체결)
  u2 holdings -2, balance +2000   (매도 체결)
--- 주문 상태 ---
  order BUY  qty=3 PARTIAL
  order BUY  qty=5 PENDING
  order SELL qty=0 COMPLETED
  order SELL qty=0 COMPLETED
--- 체결 기록 ---
  trade#... orderType=SELL qty=2   (1건)
```

### 최소 재현은 실패했다 (5/5 모두 보존됨)

barrier 기반 실행 구조에서는 위반이 재현되지 않았다.
축소에 사용한 `fails()` 는 4개 operation 을 **한꺼번에 무제한 제출**하는 구조였고,
최소재현 테스트는 **2개씩 barrier 로 묶어 실행**한다. 실행 형태가 달라
동일한 interleaving 이 나오지 않는다.

**즉 축소 결과(4 operation)는 그 harness 안에서만 유효하며,
독립된 결정론적 regression test 로 전환하는 데는 실패했다.**

### 부수적으로 관측된 이상

위 trace 에서 **SELL 주문 2건이 COMPLETED 인데 Trade 기록은 1건**이다.
`Trade` 가 `newOrder` 한쪽에만 기록되는 구조(후보 D)와 관련될 수 있으나
**이번 조사에서 원인으로 확정하지 못했다.**

---

## 6. 검증한 원인 후보

| 후보 | 검증 방법 | 결과 |
|---|---|---|
| **oracle 결함** | 순차 실행 30 operation | **기각** (위반 0) |
| **oracle 범위 오류** | 참가자 외/타 종목 Holdings 혼입 검사 | **기각** (위반 0) |
| **pending 주문의 선차감** | placeOrder 코드 확인 | **기각** (선차감 없음) |
| **동일 사용자 동시 매수·매도** | u2 가 BUY/SELL 을 barrier 로 동시 실행, 20회 반복 | **기각** (위반 0) |
| **Holdings 행 중복 생성**(후보 C) | `ORACLE_FOREIGN_HOLDINGS`, 행 수 검사 | **기각** (행 수 정확) |
| **deadlock**(후보 E) | 위반 발생 실행에서 `SHOW ENGINE INNODB STATUS` 타임스탬프 | **미확정** — 별도 실행에서 holdings 락 순서 역전 그래프를 채집했으나, **위반이 난 실행에서는 신규 deadlock 이 없었다.** 이 그래프만으로 원인이라고 간주하지 않는다 |
| **B2 의 Persistence Context stale**(@Modifying) | — | **미검증.** 최소 재현이 실패해 CAS 직후/flush 후/commit 후 상태를 비교할 결정론적 케이스를 확보하지 못했다 |
| **B2 자체가 원인** | BASE 와 동일 조건 비교 | **기각** — BASE 에도 20개 seed 전부에서 위반 발생 |

---

## 7. 확정된 근본 원인 — 아직 미확정

**근본 원인을 확정하지 못했다.** 확정된 것은 다음뿐이다.

1. **oracle 은 정상이다** (순차 실행 완벽 보존, 범위 검사 통과)
2. **동시성 조건에서만 발생한다** (worker=1 → 위반 0)
3. **B2 가 만든 결함이 아니다** (BASE 에도 존재, 오히려 BASE 가 더 심각)
4. **B2 가 해결하지도 못했다** (위반 건수 사실상 동일)
5. 최초 파괴는 **동시 실행된 두 operation 이 모두 성공한 지점**에서 일어난다

### 미확정인 이유
- 최소 재현(4 operation)이 다른 실행 형태에서 재현되지 않아
  **결정론적 regression test 로 축소하지 못했다**
- 그 결과 6번(Persistence Context probe)에 필요한
  "CAS 직후 / flush 후 / commit 후" 비교를 수행할 안정적 케이스가 없다
- 30 operation 수준에서는 재현되지만(delta 2~11로 변동),
  **완전히 결정론적이지는 않다** — 이전 보고서에서 "3회 연속 동일"이라고 쓴 것은
  표본이 부족한 서술이었고, 재측정에서 2/6/11 등으로 변동함을 확인했다

---

## 8. 수정 전에는 건드리지 않은 항목

- **production 코드 전부** — 이번 조사에서 한 줄도 수정하지 않았다
- **backlog 후보 C/E/F/G/H** — 최소 replay trace 에서 직접 원인임이
  보이지 않았으므로 승격하지 않았다
- **k6** — 계속 보류
- **기존 C7 history** — `raw/histories/seed-*.csv` 를 덮어쓰지 않았다
- **A1/A2/B1/B2 브랜치와 원시 측정값** — 모두 보존

---

## 9. 다음 조사 제안

1. `fails()` 와 동일한 실행 형태(무제한 동시 제출)로 최소 재현 테스트를 다시 작성해
   4-operation 케이스를 재현 가능하게 만든다
2. 재현되면 operation 단위가 아니라 **`trade()` 내부 단계별로** trace 를 심어
   (CAS 직후 / Holdings 락 직후 / commit 직후) 자산이 어느 단계에서 어긋나는지 본다
3. `SELL 2건 COMPLETED vs Trade 1건` 불일치를 별도로 추적한다
