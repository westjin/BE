# 수정안 D 적용 및 검증 결과

**production 코드 변경은 `fix/d-scalar-preread` 브랜치에만 적용했다. k6 는 실행하지 않았다.**

---

## 1. 확정 원인 (직전 조사에서 실측)

```
OrderService.placeOrder() 의 SELL 사전 일반 Entity 조회
  → Holdings 가 Persistence Context 에 managed 상태로 적재
  → 다른 transaction 이 Holdings 변경 후 commit
  → 같은 transaction 의 TradeService.trade() 에서 PESSIMISTIC_WRITE 로 재조회
  → lock 은 획득하지만 기존 managed entity 의 stale quantity 가 유지
  → stale 값 기준 update 로 lost update
```

---

## 2. 4개 수정안 비교

| 항목 | A (refresh) | B (사전검증도 락) | C (경계 분리) | **D (scalar 조회)** |
|---|---|---|---|---|
| lost update 방지 원리 | stale 엔티티를 DB 값으로 강제 갱신 | 사전검증부터 락을 잡아 개입 차단 | 사전검증 컨텍스트를 버림 | **엔티티를 managed 로 만들지 않아 잠금 조회가 첫 load** |
| DB query 추가 | +1 (refresh SELECT) | 0 | +1 이상 | **0** |
| lock 보유 시간 | 변화 없음 | **크게 증가** (placeOrder~커밋 전 구간) | 변화 없음 | **변화 없음** |
| PC 관리 복잡도 | 중간 | 낮음 | **높음** | **낮음** |
| 기존 사전검증 유지 | 유지 | 유지 | 유지 | **유지** |
| 변경 규모 | 1파일 1~2줄 | 1파일 1줄 | 2파일+구조 변경 | **2파일** |
| transaction 구조 변경 | 없음 | 없음 | **있음** | **없음** |
| 전제 검증 | 미검증 | 미검증 | 미검증 | **실측 완료** |

---

## 3. D 선택 근거

지시된 순서(정합성 → lock 경합 → 구조 단순성 → 추가 query)로 판단했다.

1. **정합성** — A·B·D 모두 원인을 차단하나, **D 만 전제가 실측 검증**됐다.
   scalar 조회 후 잠금 조회가 DB 최신값(93)을 반환함을 확인했다.
   A 는 refresh 대상을 빠뜨리면 재발한다.
2. **lock 경합** — **B 탈락.** placeOrder 가 매칭·체결까지 포함하는 단일 트랜잭션이라
   사전검증에서 락을 잡으면 전 구간 유지된다. 1차 실험에서 A 계열이 lock 경합으로
   실패한 전례가 있다.
3. **구조 단순성** — **C 탈락.** 트랜잭션 경계 재설계는 롤백 범위를 바꿔
   C3(자산 검증 실패 시 롤백)에 영향을 줄 수 있다.
4. **추가 query** — A 는 체결마다 refresh SELECT 추가, D 는 추가 없음(교체).

> **표현 주의**: D 가 "자산 정합성을 보장한다"고 단정하지 않는다.
> 확정할 수 있는 것은 **"사전 Entity load → stale managed Holdings →
> locking re-read → lost update 라는 확정 원인 경로를 구조적으로 제거한다"** 까지다.

---

## 4. 적용 내용 (최소 범위)

| 파일 | 변경 |
|---|---|
| `HoldingsRepository` | `findQuantityByUserAndStock` — quantity 스칼라 조회 추가 |
| `OrderService.placeOrder` | SELL 사전검증을 엔티티 조회 → 스칼라 조회로 교체 |

- `findByUserAndStockWithPessimisticLock` **유지**
- 트랜잭션 경계 / 락 범위 **변경 없음**
- 총 2파일 +34 / −2 라인

### 원인 제거 probe (`FIX_D_PROBE`)
```
1_scalar_quantity                    100
2_pc_contains_entity_after_scalar    false   <- 엔티티가 managed 되지 않음
3_db_after_other_commit               93
4_locking_entity_read                 93     <- DB 최신값
5_raw_jdbc                            93
6_pc_contains_after_lock             true    <- 잠금 조회가 첫 managed load
```
**확정 원인 경로가 제거됐다.**

---

## 5. 4-operation Before / After

동일 harness / 동일 operation / 동일 concurrency(2) / 100회.

| | Before (B2) | After (D) |
|---|---|---|
| 위반 횟수 | **100 / 100 (100%)** | **91~94 / 100** |
| **holdings delta** | **+2** | **0** ✅ |
| balance delta | −2000.00 | **−2000.00** ❌ |
| Trade count | 2 | 2 |
| deadlock / timeout | 0 / 0 | 0 / 0 |

**Holdings lost update 는 해결됐고(delta +2 → 0), balance 위반만 남았다.**

사용자별 delta (After):
```
u0[h+2 b-2000]  u1[h+2 b-2000]  u2[h-4 b+2000]  u3[h0 b0]
```
Holdings 는 완전히 보존된다(+2+2−4=0). 그러나 u2 는 4주를 팔고
**4,000원이 아니라 2,000원만 받았다.** 매도자 입금이 한 번 사라졌다.

---

## 6. C4 ~ C6 회귀

| 시나리오 | 결과 | 비고 |
|---|---|---|
| **C4** (동일 Order race 1,000회) | **PASS** — 위반 0/1000, deadlock 0 | B2 의 중복 체결 방지 regression 없음 |
| **C5** (SELL 10 ← BUY×100) | **PASS** — overfill 0 | 체결률 3/10 로 **변화 없음** |
| **C6** (PARTIAL 체인) | **PASS** — 70→50→40→0, 합계 100 | regression 없음 |

> C5 의 체결률 30% 는 이번 수정 전후가 동일하다.
> 스냅샷 타이밍으로 후보를 못 보는 요청 때문이며 **stale Holdings 와 무관**하다.
> 원인이 분리됨을 확인했다.

---

## 7. C7 — 1차 (20 seeds × 500 ops × workers 8 = 10,000 operations)

| variant | 총 위반 | HOLDINGS_NOT_CONSERVED | BALANCE_NOT_CONSERVED | 실패 seed |
|---|---|---|---|---|
| **BASE** (대책 없음) | 40 / 37 / 39 | 20 / 17 / 20 | 20 / 20 / 19 | 20개 |
| **B2-final** | 40 | **20** | 20 | 20개 |
| **FIX-D** | **20** | **0** ✅ | **20** ❌ | 20개 |

**`HOLDINGS_NOT_CONSERVED` 가 20 → 0 으로 완전히 사라졌다.**
총 위반은 40 → 20 으로 절반이 됐고, 남은 것은 전부 balance 다.

deadlock / lock timeout: 0 (기록상 N/A — C7 은 개별 요청 실패를 세지 않음)

---

## 8. C7 — 확장 (미수행)

**수행하지 않았다.** 확장 조건은 "500 ops 에서 20개 seed 모두 invariant violation 0"
인데, `BALANCE_NOT_CONSERVED` 가 20건 남아 조건을 충족하지 못했다.

---

## 9. 남은 위반의 원인 — 실측으로 확정

지시대로 위반 trace 를 근거로 다음 원인 후보를 승격한다.

### Accounts 에도 동일한 메커니즘이 있다

`User.account` 는 `@OneToOne(mappedBy = "user", ...)` 이며 **fetch 를 지정하지 않아
기본값 EAGER** 다. 따라서 `OrderService.placeOrder:44` 의
`userRepository.findByUsername(username)` 이 User 를 로드할 때
**Accounts 가 함께 영속성 컨텍스트에 managed 로 올라간다.**

측정 (`ACCOUNTS_PATH_PROBE`):
```
2_accounts_managed_after_user_load   true         <- User 로드만으로 managed
3_balance_in_pc                      1000000.00
4_db_after_other_commit               995000.00   <- 다른 트랜잭션 커밋
5_locking_read                       1000000.00   <- 낡은 값 반환
6_raw_jdbc                            995000.00
```

Holdings 와 **완전히 동일한 구조**다. 다만 진입점이 다르다:
- Holdings: SELL 사전검증의 명시적 엔티티 조회 (D 로 제거됨)
- Accounts: **User 조회에 딸려오는 EAGER 연관관계** (남아 있음)

### 아직 수정하지 않았다
지시에 따라 Accounts 추가 수정은 진행하지 않았다.
원인만 실측으로 확정해 다음 단계 후보로 승격한다.

---

## 10. 남은 한계

- **BALANCE_NOT_CONSERVED 20건 미해결.** 원인은 확정됐으나 수정하지 않았다.
- **C7 확장(20,000 ops) 미수행** — 1차 조건 미충족
- **k6 미수행** — C7 확장 통과 후에만 진행
- **C5 체결률 30%** — 이번 수정과 무관, 별도 과제
- backlog E/F/G/H 는 손대지 않았다
- 기존 BASE / B2 / C7 raw 기록과 history 는 모두 보존했다

---

## 11. 다음 단계 제안

1. `User.account` 의 fetch 전략 또는 `placeOrder` 의 User 조회 방식을 검토해
   Accounts 가 사전에 managed 되지 않도록 한다 (Holdings 와 동일한 접근)
2. 수정 후 4-op 100회 → C4~C6 → C7 500ops 재실행
3. C7 이 0 이면 20,000 ops 로 확장
4. 확장 통과 후에만 k6
