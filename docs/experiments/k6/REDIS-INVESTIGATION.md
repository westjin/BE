# Redis 호가 Before/After 재측정 가능성 조사

**결론: 현재 상태로는 공식 재측정을 진행할 수 없다.** 아래 근거를 먼저 해소해야 한다.

---

## 1. 정확한 commit 후보 (git history 실측)

| commit | 날짜 | 내용 | 호가 조회 방식 |
|---|---|---|---|
| `98fb46f` | 2025-07-10 | [FEAT] 호가 랜덤 생성 로직 구현 | **DB** (`hogaService.getHogas` → `StockDetailRepository`) |
| `fd30f83` | 2025-07-14 | [FEAT] 호가 의존성 추가 및 config 구성 | Redis 의존성·`RedisConfig` 도입 |
| `9a203e3` | 2025-07-14 | [FEAT] 호가 레디스 서비스 구현 | **Redis** (`hogaRedisService.getHoga`) |
| `a762c41` | 2025-07-20 | [FEAT] 주문 타입 기반으로 주문 찾기 | Redis (동일) |
| `c59d7f6` | 2025-09-06 | [FEAT] 호가 캐시-퍼스트 조회 및 리프레시 API | Redis + **DB fallback** |

### 후보 쌍 A — 진짜 "Redis 도입 전/후"
- **Before**: `98fb46f` — Redis 의존성이 `build.gradle` 에 **없음**(0건), DB 조회
- **After** : `9a203e3` — `hogaRedisService.getHoga` 로 Redis 조회

### 후보 쌍 B — "캐시-퍼스트 도입 전/후"
- **Before**: `a762c41`
- **After** : `c59d7f6`

**중요**: 쌍 B 는 **양쪽 다 Redis 를 쓴다.** 변경 내용은
"캐시 미스 시 DB 로 폴백하고 결과를 캐시에 채우는 것"이다.
즉 **"Redis 도입으로 빨라졌다"는 서사에 해당하지 않는다.**
성능이 아니라 **정합성/가용성** 개선에 가깝다.

`c59d7f6` 의 diff 는 `HogaController` 와 `HogaCacheRefresher` 2개 파일뿐이며,
**Redis 외 다른 성능 관련 변경은 동반되지 않았다.**

---

## 2. API contract 비교

| | `98fb46f` (Before) | `9a203e3` (After) |
|---|---|---|
| endpoint | `GET /auth/api/hoga?code={stockCode}` | `GET /auth/api/hoga/{stockCode}` |
| 파라미터 | **query string** | **path variable** |
| 반환 | `ResponseEntity<List<HogaDto>>` | `List<HogaDto>` |

**API 경로와 파라미터 방식이 다르다.**
따라서 거래 API 처럼 "동일 k6 script 로 그대로 비교"할 수 없고,
**variant 별로 요청 경로를 분기하는 스크립트**가 필요하다.

`a762c41` ↔ `c59d7f6`(쌍 B)는 경로가 `GET /auth/api/hoga/{stockCode}` 로 **동일**하다.

---

## 3. 재측정을 막는 blocker

| blocker | 상태 | 필요 조치 |
|---|---|---|
| **Redis 미실행** | 컨테이너 없음, 6379 리슨 없음, `redis-cli` 없음 | Redis 컨테이너 기동 필요 |
| **API 경로 상이** (쌍 A) | query param ↔ path variable | k6 script 를 variant 별로 분기 |
| **테스트 데이터** | 호가는 `StockDetail`(현재가) 기반 생성 | 두 commit 에서 동일한 `stock_detail` seed 필요 |
| **캐시 워밍 상태** | Redis 캐시가 비면 첫 요청이 느림 | warm-up 절차를 캐시까지 포함하도록 설계 |
| **인증** | `/auth/api/hoga` 는 permit-all 경로에 포함될 수 있음 | 각 commit 의 `permit-all-paths` 확인 필요 |

---

## 4. 재측정 계획 (blocker 해소 후)

거래 API 벤치마크와 **동일한 구조**를 재사용한다.

1. Redis 컨테이너 기동 (`redis:7`, 6379)
2. worktree 2개 생성: `benchmark/hoga-before`(98fb46f), `benchmark/hoga-after`(9a203e3)
3. harness 이식 — 단 **호가용 perf fixture** 가 별도로 필요하다
   (`stock_detail` seed + 호가 생성 트리거)
4. k6 script `k6/hoga-load.js` 작성 — variant 별 경로 분기
5. 동일 warm-up → 동일 RATE/DURATION → 3회 반복
6. `BEFORE-AFTER-HOGA.md` 자동 생성

**과거 기억하던 개선율에 결과를 맞추지 않는다.**
새 측정값이 과거 기억과 다르면 **현재 동일 환경 재측정값을 최종 근거로 사용한다.**

---

## 5. 권고

거래 정합성 Before/After 가 이번 작업의 본 서사이므로,
**Redis 호가는 그것이 끝난 뒤 별도 과제로 진행**하기를 권한다.

특히 쌍 B(`a762c41` ↔ `c59d7f6`)는 양쪽 다 Redis 를 쓰므로
**"Redis 도입 성능 개선" 사례로 쓸 수 없다.** 쓰려면 쌍 A 를 써야 하고,
그 경우 API 경로 차이를 스크립트에서 흡수해야 한다.
