# k6 실행 환경

## 대상 API (실제 코드에서 확인)

| 항목 | 값 | 출처 |
|---|---|---|
| endpoint | `POST /api/orders` | `OrderController:29-30` |
| HTTP method | POST | `@PostMapping` |
| request body | `{stockCode, quantity, orderType, price}` | `OrderRequestDto` |
| 인증 | **필요** — `access` 쿠키의 JWT | `JWTFilter:60-75` |
| 정상 response | `200 OK` + `OrderResponseDto` | `OrderController:36-37` |

### response 로 체결 성공/실패를 구분할 수 있는가 — **부분적으로 가능**

`OrderResponseDto` 는 `status` 필드를 포함한다(`OrderResponseDto:18`).

| status | 의미 |
|---|---|
| `COMPLETED` | 전량 체결 |
| `PARTIAL` | 부분 체결 |
| `PENDING` | 접수됐으나 미체결 (상대 주문 없음) |

따라서 **HTTP 200 과 "실제 거래 체결"을 분리해 측정할 수 있다.**
다만 응답에 체결 수량·재시도 횟수는 없으므로, `candidate_retry` 같은 지표는
서버가 노출하지 않는 한 **N/A** 로 남는다(추정하지 않는다).

## 인증 우회 방식 (명시)

만료된 OAuth/KIS/S3 연동은 **되살리지 않았다.** 대신:

- `JWTFilter` 는 `access` 쿠키의 JWT 만 검증하고 **OAuth 서버를 호출하지 않는다**
  (`JWTFilter:60-110` 확인)
- 따라서 production 과 **동일한 `JWTUtil`** 로 로컬에서 access 토큰을 발급해 사용한다
- 즉 **인증 필터를 우회하는 것이 아니라, 유효한 토큰을 로컬에서 만들어 쓴다.**
  실제 인증 경로(`JWTFilter` → `SecurityContextHolder` → `AuthenticationUtils`)를
  그대로 통과한다

검증:
```
인증 없이 POST /api/orders  -> HTTP 401
access 쿠키 포함 POST       -> HTTP 200
```

## perf 프로파일 (`application-perf.yml`)

| 설정 | 값 | 이유 |
|---|---|---|
| `server.port` | **8081** | 8080 은 로컬의 다른 컨테이너가 사용 중 |
| DB | `localhost:3307/test_db` | correctness 검증과 동일 DB |
| HikariCP pool | 100 (`PERF_POOL_SIZE`) | 커넥션 풀이 병목이 되지 않도록 |
| flyway | disabled | 기존 스키마 사용 |
| `permit-all-paths` | `/perf/**` 추가 | fixture·토큰 발급만 허용. **거래 API 는 인증 유지** |
| 스케줄러 | **비활성화** | `ChartScheduler` 가 30초마다 KIS 호출 → 측정 오염 (`@Scheduled` 7개) |
| 외부 연동 env | 더미값 | placeholder 해석용. 스케줄러를 껐으므로 실제 호출 없음 |

## perf 전용 코드 (production 거래 로직 무수정)

| 클래스 | 역할 | 격리 |
|---|---|---|
| `PerfFixtureController` | fixture 준비 + 토큰 발급 (`/perf/setup`, `/perf/state`) | `@Profile("perf")` |
| `PerfSchedulingDisabler` | `TaskScheduler` 를 no-op 으로 교체 | `@Profile("perf")` |

**`OrderService` / `TradeService` / `OrderMatchingService` 는 수정하지 않았다.**

## 실행 환경 (실측)

| 항목 | 값 |
|---|---|
| k6 | v0.54.0 (linux/amd64) |
| MySQL | 8.0.46, `max_connections=151` |
| isolation | 서버 기본 REPEATABLE-READ / `placeOrder` 만 READ_COMMITTED |
| 브랜치 | `fix/e-accounts-lazy` |
