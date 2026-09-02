# seed-1000 자산 보존 위반 원인 조사

**production 코드는 수정하지 않았다. k6 도 실행하지 않았다.**
목적은 새 해결책을 만드는 것이 아니라 원인을 좁히는 것이다.

---

## 0. seed 와 interleaving 재현성 (정정)

**동일 seed 는 operation sequence 만 재생성한다. thread/transaction interleaving 은 고정하지 않는다.**

`Random(seed)` 로 만드는 것은 "누가 / 어떤 타입 / 몇 주" 목록뿐이다.
그 목록을 worker 들이 실행할 때의 스케줄링 순서, DB 락 획득 순서,
커밋 시점은 seed 와 무관하게 매 실행마다 달라진다.

따라서 이 조사에서 "동일 seed 재현"이라는 말은
**operation sequence 재현**을 뜻하며 **failure schedule 재현**을 뜻하지 않는다.
이 구분이 아래 결과 해석의 전제다.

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

- BASE 는 20개 seed 전부에서 위반하며, 위반 규모가 B2 보다 크다
- **BASE 에서는 Holdings 증감이 양방향으로 관측됐다**(-80 ~ +13)
- **B2 에서는 이번 측정 범위에서 감소 방향 위반만 관측됐다**(+2 ~ +11)

> 표현 주의: 위 사실만으로 "B2 가 자산 복제를 막았다"고 단정하지 않는다.
> 측정 범위가 다르고 interleaving 이 고정되지 않으므로,
> **관측된 방향의 차이**로만 기록한다. 실제로 아래 4-op 재현 실험에서는
> B2 에서도 holdings 가 **증가**하는 방향(delta +2)이 관측됐다.

또한 **B2 가 이 결함을 해결하지 못했다.** 위반 건수는 40 vs 39~40 으로 사실상 동일하다.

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

> **명칭 정정**: 아래 4-operation 결과는 "최소 재현 케이스"가 아니라
> **"기존 concurrent harness 에서 failure 를 유지한 최소 operation subset"** 이다.
> harness 의 실행 모델(동일 ExecutorService, barrier 없는 일괄 submit)에
> 의존하며, 실행 모델이 바뀌면 재현되지 않을 수 있다.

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

## 5. 동일 harness 에서 4-op subset 재현률

`fails()` 와 **완전히 동일한 실행 모델**로 재실행했다:
동일 `ExecutorService`(고정 2), 동일 submit 방식, **barrier 추가 없음**,
동일 cleanup/transaction 구조.

```
실행 = 100 / 위반 = 100 (100.0%)
  run0 holdingsDelta=2 balanceDelta=-2000.00 trades=2
  run1 holdingsDelta=2 balanceDelta=-2000.00 trades=2
  ... (100회 전부 동일)
```

**재현률 100%, delta 전부 동일하다.**

> **정정**: 이전 보고서에서 "최소 재현 실패(5/5 보존)"라고 기록했는데,
> 그것은 내가 barrier 를 추가한 다른 실행 모델로 테스트했기 때문이다.
> **축소 자체는 유효했고, 잘못된 것은 재현 테스트의 실행 모델이었다.**

주의: 이 재현의 delta 는 **holdings +2 / balance -2000** 으로,
C7 원본 실행(holdings -6 / balance +6000)과 **방향이 반대**다.
같은 결함이 interleaving 에 따라 양방향으로 나타남을 보여준다.

---

## 6. Persistence Context probe — 근본 원인 확정

### 실제 코드 경로 (추적 결과)

| 위치 | 동작 |
|---|---|
| `OrderService.placeOrder:74` | SELL 주문 시 `findByUserAndStock`(**일반 조회**)로 Holdings 를 읽어 영속성 컨텍스트에 managed 상태로 올린다 |
| `TradeService.trade:60` | **같은 트랜잭션**에서 같은 row 를 `findByUserAndStockWithPessimisticLock`(**잠금 조회**)로 다시 조회한다 |

### 측정 결과 (`PersistenceContextProbeTest`)

```
1_plain_read              100    <- OrderService:74 일반 조회로 managed
2_db_after_other_commit    93    <- 다른 트랜잭션이 -7 하고 커밋
3_after_pessimistic_read  100    <- TradeService:60 잠금 재조회 결과
3_same_instance          true    <- 동일 인스턴스, 갱신되지 않음
4_raw_jdbc                 93    <- 실제 DB 값
5_after_refresh            93    <- em.refresh 하면 정정됨
```

**`PESSIMISTIC_WRITE` 조회가 DB 최신값(93)이 아니라 1차 캐시의 낡은 값(100)을 반환했다.**

락은 실제로 획득되지만 **이미 managed 인 엔티티는 갱신되지 않는다.**
이후 `sellerHoldings.setQuantity(100 - tradeQty)` → `save()` 하면
다른 트랜잭션이 만든 변경이 **덮어써진다(lost update)**.

### 인과 검증

사전 일반 조회 없이 잠금 조회가 첫 접촉인 경우:
```
1_db_after_other_commit          93
2_first_touch_is_locking_read    93   <- 최신값을 본다
3_raw_jdbc                       93
```

**문제는 "잠금 조회" 자체가 아니라 "이미 managed 인 엔티티의 잠금 재조회"다.**
가설이 아니라 두 조건을 분리한 실측으로 확인했다.

### 손실 방향 설명

| 다른 트랜잭션의 변경 | 덮어쓰기 결과 |
|---|---|
| 매도로 보유 감소 | 감소가 사라져 보유가 **늘어남** |
| 매수로 보유 증가 | 증가가 사라져 보유가 **줄어듦** |

양방향 모두 가능하며, 실제로 C7(감소)과 4-op 재현(증가) 양쪽이 관측됐다.

---

## 7. SELL COMPLETED / Trade 불일치 추적

4-op subset 실행에서 주문 기준 체결량과 Trade 기록을 대조했다.

```
order#185622 BUY  remaining=3 status=PARTIAL
order#185623 SELL remaining=0 status=COMPLETED
order#185624 BUY  remaining=3 status=PARTIAL
order#185625 SELL remaining=0 status=COMPLETED
trade#42881 type=SELL qty=2
trade#42882 type=BUY  qty=2
--- 대조 ---
SELL 주문 기준 체결량 = 4 (최초 4 - 잔량 0)
Trade 기록 수량 합계  = 4
일치 여부 = true
```

**이 실행에서는 일치한다.** 이전에 관측한 "SELL 2건 COMPLETED / Trade 1건"은
barrier 기반 실행의 다른 interleaving 결과였다.

**후보 D 로 단정하지 않는다.** 불일치가 재현되는 조건을 아직 특정하지 못했으므로
관측 사실만 기록한다.

---

## 8. 확정된 근본 원인

**확정: `OrderService.placeOrder:74`(일반 조회) → `TradeService.trade:60`(잠금 재조회)
경로에서, 이미 영속성 컨텍스트에 managed 인 Holdings 엔티티를
`PESSIMISTIC_WRITE` 로 재조회해도 1차 캐시의 낡은 값이 반환된다.**

근거:
1. 직접 측정으로 managed=100 / DB=93 / 잠금조회 후=100 확인
2. 사전 일반 조회를 제거하면 최신값을 봄 (인과 분리)
3. `em.refresh(entity, PESSIMISTIC_WRITE)` 하면 93 으로 정정됨
4. 4-op subset 100회 재현 (100%)
5. 순차 실행에서는 위반 없음 (동시성 조건 필요)
6. BASE 에도 동일 경로가 존재 (attribution 결과와 일치)

### 아직 확정하지 못한 것
- **Accounts 에도 같은 경로가 있는지** — `placeOrder` 는 Accounts 를 일반 조회하지
  않으므로 동일 메커니즘은 아닐 수 있으나, balance 위반이 함께 나타나는 이유는
  Holdings lost update 로 체결 수량이 어긋난 결과일 가능성이 있다. **미검증.**
- **SELL/Trade 불일치**의 재현 조건

---

## 9. 다음 최소 수정안 (아직 적용하지 않음)

원인이 확정됐으므로 수정 방향을 제시하되, **적용하지 않았다.**

가능한 최소 수정 (택일, 각각 검증 필요):
1. `TradeService` 의 잠금 조회 직후 `em.refresh(holdings, PESSIMISTIC_WRITE)`
2. `OrderService.placeOrder` 의 SELL 사전검증을 제거하거나 락 조회로 통일
3. 사전검증과 체결을 다른 영속성 컨텍스트로 분리

**어느 것도 아직 적용하지 않았다.** 수정 후에는 4-op 재현 테스트(100회)와
C7(20 seeds)을 다시 돌려 효과를 확인해야 한다.

> **표현 주의**: 어떤 수정안도 "자산 정합성을 보장한다"고 단정하지 않는다.
> 현재 확정할 수 있는 것은 **"사전 Entity load → stale managed Holdings →
> locking re-read → lost update 라는 이번 확정 원인 경로를 구조적으로 제거한다"**
> 까지다. 전체 자산 정합성은 회귀·randomized 검증이 통과한 뒤에만 판단한다.

---

## 10. 아직 하지 않은 것

- **production 코드 수정** — 이번 조사에서 한 줄도 수정하지 않았다
- **backlog E/F/G/H 수정**
- **k6**
- **새로운 동시성 전략 비교**
- 기존 raw history / A1·A2·B1·B2 기록 — 모두 보존
