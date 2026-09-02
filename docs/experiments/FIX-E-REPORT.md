# Accounts BALANCE invariant 수정 및 검증 결과

브랜치: `fix/e-accounts-lazy` (production 수정은 이 브랜치에만 적용)

---

## 1. User.account fetch 전략 확인

```java
// src/main/java/com/example/iotl/entity/User.java:62 (수정 전)
@OneToOne(mappedBy = "user", cascade = CascadeType.ALL, orphanRemoval = true)
private Accounts account;
```

**`fetch` 속성이 없다.** `@OneToOne` 의 JPA 기본값은 **EAGER** 다.
같은 클래스의 `@OneToMany` 들은 기본값이 LAZY 라 영향이 없고, Accounts 만 해당된다.

---

## 2. 후보 A — `fetch = LAZY` : **실측 결과 무효**

선언만 믿지 않고 provider 동작을 측정했다.

`LAZY_FETCH_PROBE` (fetch = LAZY 적용 후):
```
1_isLoaded_account       true         <- PersistenceUnitUtil.isLoaded, LAZY 인데도 로드됨
2_account_ref_class      Accounts     <- 프록시가 아니라 실제 엔티티
3_em_contains_account    true         <- 영속성 컨텍스트에 managed
4_hibernate_initialized  true
5_db_after_other_commit  995000.00
6_locking_read          1000000.00    <- 여전히 낡은 값
7_raw_jdbc               995000.00
```

**`fetch = LAZY` 를 선언해도 Accounts 가 그대로 로드된다.**

이유: `mappedBy` 인 `@OneToOne`(역방향)은 연관이 null 인지 판단하려면 조회가 필요해서
provider 가 프록시로 대체할 수 없다. 선언과 실제 동작이 다른 대표적 사례다.

> `User.java` 의 `fetch = LAZY` 선언은 되돌리지 않고 유지했다.
> 해가 없고 의도를 명시하는 효과가 있으나, **이것만으로는 문제가 해결되지 않는다.**

---

## 3. 후보 B — userId scalar 조회 + `getReference` : **채택**

후보 A 가 무효였으므로, User 엔티티 자체를 로드하지 않는 방식으로 전환했다.
구조를 크게 바꾸지 않는 최소 변경이다.

`USER_REF_PROBE` (적용 전 전제 검증):
```
1_scalar_user_id           43622
2_user_ref_initialized     false        <- getReference 는 프록시, SELECT 없음
3_db_after_other_commit    995000.00
4_locking_read             995000.00    <- DB 최신값
5_raw_jdbc                 995000.00
```

### 적용 내용 (최소 범위)

| 파일 | 변경 |
|---|---|
| `UserRepository` | `findUserIdByUsername` — 식별자 스칼라 조회 추가 |
| `OrderService.placeOrder` | `findByUsername`(엔티티) → 스칼라 조회 + `em.getReference` |
| `User.account` | `fetch = LAZY` 명시 (의도 표현, 단독으로는 무효) |

- `accountsRepository.findByUserWithPessimisticLock` **유지** (authoritative validation)
- 트랜잭션 경계 / 락 범위 **변경 없음**
- `Order` 의 연관관계 설정에는 식별자만 필요하므로 프록시로 충분하다

---

## 4. 4-operation regression

동일 harness / 동일 operation / concurrency 2 / 100회.

| | B2 (수정 전) | FIX-D (Holdings 수정) | **FIX-E (Accounts 수정)** |
|---|---|---|---|
| 위반 횟수 | **100 / 100** | 91~94 / 100 | **0 / 100** |
| holdings delta | +2 | **0** | **0** |
| balance delta | −2000.00 | −2000.00 | **0.00** |
| Trade count | 2 | 2 | 2 |
| deadlock / timeout | 0 / 0 | 0 / 0 | 0 / 0 |

---

## 5. C1 ~ C6 회귀 확인

| 시나리오 | 결과 |
|---|---|
| C1 (중복 체결) | **PASS** |
| C2 (PARTIAL 체인) | **PASS** |
| C3 (자산 검증 실패 롤백) | **PASS** |
| C4 (동일 Order race 1,000회) | **PASS** — 위반 0/1000 |
| C5 (SELL 10 ← BUY×100) | **PASS** — overfill 0, 체결률 3/10 변화 없음 |
| C6 (PARTIAL 체인) | **PASS** |

regression 없음. C5 체결률 30% 는 이번 수정과 무관하며 이전과 동일하다.

---

## 6. C7 — 요구된 기록 형식

**`BALANCE_NOT_CONSERVED` Before 20 → After 0**

| variant | 총 연산 | 총 위반 | HOLDINGS_NOT_CONSERVED | BALANCE_NOT_CONSERVED | 실패 seed |
|---|---|---|---|---|---|
| BASE (대책 없음) | 10,000 | 40 / 37 / 39 | 20 / 17 / 20 | 20 / 20 / 19 | 20개 |
| B2-final | 10,000 | 40 | **20** | **20** | 20개 |
| FIX-D | 10,000 | 20 | **0** | **20** | 20개 |
| **FIX-E** | 10,000 | **0** | **0** | **0** | **없음** |
| **FIX-E (확장)** | **20,000** | **0** | **0** | **0** | **없음** |

조건(500 ops 에서 20개 seed 모두 0)을 충족해 seed 당 1,000 ops 로 확장했고,
확장 결과도 0 이다.

### 결과 표현

**20,000 operation 범위에서 정의한 자산 보존 불변식 위반이 관측되지 않았다.**

완전성을 주장하지 않는다. 이는 20 seeds × 1,000 ops × 8 workers 라는
탐색 범위에서의 관측이며, 다른 operation history 나 다른 부하에서
위반이 없음을 증명하지 않는다.

---

## 7. 확정 원인 정리 (두 경로 모두)

동일한 메커니즘이 두 진입점으로 나타났다.

```
사전 Entity load → stale managed entity → locking re-read → lost update
```

| 대상 | 진입점 | 수정 |
|---|---|---|
| **Holdings** | `placeOrder` SELL 사전검증의 명시적 엔티티 조회 | quantity 스칼라 조회로 교체 (FIX-D) |
| **Accounts** | `placeOrder` 의 `findByUsername` → `User.account` EAGER 연관 | userId 스칼라 조회 + `getReference` (FIX-E) |

두 경우 모두 **잠금 조회 자체는 정상**이었고, 문제는 그 전에 엔티티가
영속성 컨텍스트에 올라와 있었다는 점이다.

---

## 8. 남은 한계

- **C5 체결률 30%** — 동시 진입 시 스냅샷 타이밍으로 후보를 못 보는 요청이 생긴다.
  안전성 불변식은 충족하나 처리량 특성으로 남아 있다. 이번 수정과 무관.
- **탐색 범위의 한계** — 20,000 operation 은 넓은 공간의 일부다.
- **backlog E/F/G/H** — 손대지 않았다.
- 기존 BASE / B2 / FIX-D raw 기록과 history 는 모두 보존했다.

---

## 9. k6

**C7 20,000 operation 검증을 통과했으므로 보류 해제 조건을 충족한다.**
다음 단계에서 진행 가능하다.
