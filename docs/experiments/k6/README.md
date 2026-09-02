# k6 API-level 성능 검증

## 목적

**운영 SLO 달성 여부를 증명하는 것이 아니다.**
최종 거래 정합성 개선안이 적용된 API 를 동일 로컬 환경에서 부하를 증가시키며
호출했을 때 **end-to-end 성능이 어떻게 변화하는지** 측정한다.

## 두 축의 구분

| 축 | 도구 | 무엇을 답하는가 |
|---|---|---|
| **correctness** | JUnit + MySQL invariant 테스트 (C1~C7) | 동시 실행 순서가 달라져도 거래 불변식이 깨지는가 |
| **performance** | k6 HTTP API load test | 부하가 늘 때 end-to-end 비용이 어떻게 변하는가 |

**k6 결과만으로 거래 정합성을 증명하지 않는다.**
정합성은 `docs/experiments/raw/final_correctness.csv` 의 C1~C7 결과가 담당한다.

## 디렉터리

```
docs/experiments/k6/
├── README.md          이 문서
├── environment.md     실행 환경과 인증 우회 방식
├── METRICS.md         지표 정의 (정의/이유/방법/기준/한계)
├── raw/               k6 --out json 원시 metric
├── logs/              console log (실행 컨텍스트 포함)
├── reports/           Web Dashboard HTML report
├── summaries/         handleSummary() JSON
└── screenshots/       Web Dashboard 캡처
```

## 실행 방법

### 1) MySQL 확인
```bash
docker exec iotl-test-mysql mysql -utest_user -ptest_pass -e "SELECT 1;"
```

### 2) 앱 기동 (별도 터미널)
```bash
./scripts/start-perf-server.sh
```
준비 확인:
```bash
curl "http://localhost:8081/perf/state?stockCode=PERF01"
```

### 3) 부하 테스트
```bash
./scripts/run-k6-trading.sh <RATE> <DURATION> <RUN_LABEL>
```

실행하면 Web Dashboard 가 **http://127.0.0.1:5665** 에서 자동으로 열린다.
