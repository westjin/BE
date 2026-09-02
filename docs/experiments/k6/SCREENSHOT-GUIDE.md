# 포트폴리오 캡처 가이드

`./scripts/open-k6-reports.sh` 를 실행하면 아래 리포트가 순서대로 열립니다.
각 화면에서 **표에 적힌 항목이 반드시 보이도록** 캡처하세요.

저장 위치: `docs/experiments/k6/screenshots/`
권장 파일명: `<번호>-<variant>-<rate>rps-<화면>.png`
예: `01-base-50rps-summary.png`

---

## 캡처 목록

### 1. BASE 50 req/s — Summary
- 파일: `01-base-50rps-summary.png`
- 화면: HTML 리포트의 **Summary** 섹션

반드시 보여야 할 것:

| 항목 | 어디서 보이는가 |
|---|---|
| variant (BASE) | 파일명 / 브라우저 탭 제목 |
| RATE (50 req/s) | 파일명 |
| duration | Summary 상단 test duration |
| p95 / p99 | `http_req_duration` 행 |
| achieved rate | `http_reqs` 의 rate |
| http_req_failed | `http_req_failed` 행 |
| dropped iterations | `dropped_iterations` 행 (없으면 0) |

### 2. FIX-E 50 req/s — Summary
- 파일: `02-fixe-50rps-summary.png`
- **1번과 동일한 항목**이 보이도록 같은 위치를 캡처하세요.
- 1번과 나란히 두면 그대로 Before/After 비교 자료가 됩니다.

### 3. BASE 100 req/s — Overview
- 파일: `03-base-100rps-overview.png`
- 화면: **Overview** 탭 (시계열 그래프)

반드시 보여야 할 것: VUs 그래프, Request Rate 그래프, Response Time 그래프,
그리고 steady-state 구간(초반 ramp 이후 평탄한 구간)이 화면에 들어올 것.

### 4. FIX-E 100 req/s — Overview
- 파일: `04-fixe-100rps-overview.png`
- 3번과 동일 항목. 가장 높은 부하에서의 거동 비교용입니다.

### 5. BASE 25 req/s — Summary
- 파일: `05-base-25rps-summary.png`
- 저부하 기준선. 1번과 동일 항목.

### 6. FIX-E 25 req/s — Summary
- 파일: `06-fixe-25rps-summary.png`

### 7. (선택) p95 비교용 나란히 캡처
- 파일: `07-p95-comparison.png`
- BASE 와 FIX-E 리포트를 창 두 개로 나란히 띄우고
  `http_req_duration` 행이 동시에 보이게 캡처하세요.
- 부하 단계는 50 req/s 를 권장합니다.

### 8. (선택) 실행 컨텍스트
- 파일: `08-run-context.png`
- 대상: `docs/experiments/k6/logs/session-*.log` 의 상단

반드시 보여야 할 것: MySQL 버전, isolation, max_connections,
BASE/FIX-E commit hash, DURATION, RATES, warm-up 설정.

포트폴리오에서 **"동일 조건에서 측정했다"**를 뒷받침하는 근거 화면입니다.

---

## 캡처 시 주의

- **BASE 가 빠르게 나오더라도 성능 우위로 설명하지 마세요.**
  BASE 는 correctness 결함이 있는 버전입니다(C7 자산 보존 위반 다수).
  이 측정의 목적은 "정합성 개선으로 어떤 성능 비용/변화가 생겼는가"입니다.
- 절대 latency 기준(예: "p95 200ms 이하 달성")을 쓰지 마세요.
  production SLO 를 모르므로 **동일 로컬 환경의 상대 비교**로만 표현합니다.
- 수치를 옮겨 적을 때는 `BEFORE-AFTER.md` 의 **중앙값**을 쓰세요.
  단일 run 값은 회차 편차가 있습니다.

## 100 req/s 강화 측정 결과가 있다면

`./scripts/run-k6-100rps-deep.sh` 를 실행했다면 추가로 캡처하세요.

### 9. FIX-E 100 req/s (120s) — Summary
- 파일: `09-fixe-100rps-deep-summary.png`
- 대상: `reports/deep-fixe-100rps-deep01-*.html`
- 1번과 동일 항목 + **duration 이 120s 인지** 확인

### 10. BASE 100 req/s (120s) — Summary
- 파일: `10-base-100rps-deep-summary.png`
- 대상: `reports/deep-base-100rps-deep01-*.html`

강화 측정 수치는 `BEFORE-AFTER-100RPS.md` 의 **중앙값과 min~max 범위**를 쓰세요.
5회 측정이므로 회차 편차를 함께 제시할 수 있습니다.

---

## 실시간 대시보드도 보고 싶다면

벤치마크 **실행 중** http://127.0.0.1:5665 에서 실시간 그래프를 볼 수 있습니다.
다만 자동 실행 스크립트는 24회 run 을 연속으로 돌리므로,
실시간 화면 캡처가 필요하면 별도로 아래를 실행하세요.

```bash
cd /home/seojin/projects/BE-benchmark-fix-e && ./scripts/start-perf-server.sh   # 터미널 1
./scripts/run-k6-trading.sh 50 120s live         # 터미널 2
```
