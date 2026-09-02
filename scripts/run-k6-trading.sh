#!/bin/bash
# k6 거래 API 부하 테스트 실행 스크립트
#
# 사용법:
#   ./scripts/run-k6-trading.sh <RATE> <DURATION> <RUN_LABEL>
# 예:
#   ./scripts/run-k6-trading.sh 10 120s low
#
# 실행 전 준비:
#   1) MySQL 컨테이너(iotl-test-mysql, 3307)가 떠 있어야 한다
#   2) 앱이 perf 프로파일로 8081 포트에 떠 있어야 한다
#      -> ./scripts/start-perf-server.sh
set -euo pipefail

RATE="${1:?RATE 를 지정하세요 (예: 10)}"
DURATION="${2:?DURATION 을 지정하세요 (예: 120s)}"
RUN_LABEL="${3:?RUN_LABEL 을 지정하세요 (예: low)}"

BASE_URL="${BASE_URL:-http://localhost:8081}"
K6_BIN="${K6_BIN:-$HOME/.local/bin/k6}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/docs/experiments/k6"

RUN_ID="$(date +%Y%m%d-%H%M%S)"
STAMP="${RUN_LABEL}-${RUN_ID}"

RAW_JSON="$OUT/raw/${STAMP}.json"
LOG="$OUT/logs/${STAMP}.log"
HTML="$OUT/reports/${STAMP}.html"
SUMMARY="$OUT/summaries/${STAMP}.json"

mkdir -p "$OUT/raw" "$OUT/logs" "$OUT/reports" "$OUT/summaries" "$OUT/screenshots"

# ── 실행 컨텍스트 수집 (console log 에도 남긴다) ──
GIT_BRANCH="$(git -C "$ROOT" rev-parse --abbrev-ref HEAD 2>/dev/null || echo N/A)"
GIT_COMMIT="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo N/A)"
GIT_STATUS="$(git -C "$ROOT" status --short 2>/dev/null | head -20 || echo N/A)"
K6_VERSION="$("$K6_BIN" version 2>/dev/null || echo 'k6 미설치')"
MYSQL_VERSION="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e 'SELECT VERSION();' 2>/dev/null | tail -1 || echo N/A)"
DB_ISOLATION="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e 'SELECT @@transaction_isolation;' 2>/dev/null | tail -1 || echo N/A)"
MAX_CONN="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e "SHOW VARIABLES LIKE 'max_connections';" 2>/dev/null | awk '{print $2}' | tail -1 || echo N/A)"

{
  echo "=============================================================="
  echo " k6 거래 API 부하 테스트"
  echo "=============================================================="
  echo " 실행 시각      : $(date '+%Y-%m-%d %H:%M:%S %Z')"
  echo " run_id         : $RUN_ID"
  echo " run_label      : $RUN_LABEL"
  echo " RATE           : $RATE req/s"
  echo " DURATION       : $DURATION"
  echo " BASE_URL       : $BASE_URL"
  echo "--------------------------------------------------------------"
  echo " git branch     : $GIT_BRANCH"
  echo " git commit     : $GIT_COMMIT"
  echo " git status     :"
  echo "$GIT_STATUS" | sed 's/^/                  /'
  echo "--------------------------------------------------------------"
  echo " k6 version     : $K6_VERSION"
  echo " MySQL version  : $MYSQL_VERSION"
  echo " isolation      : $DB_ISOLATION"
  echo " max_connections: $MAX_CONN"
  echo "=============================================================="
  echo ""
} | tee "$LOG"

# ── DB lock 카운터 before ──
LOCK_BEFORE="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B \
  -e "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits','Innodb_row_lock_time','Com_select','Com_update','Com_insert','Com_commit','Com_rollback');" 2>/dev/null || echo '')"
echo "[DB counters BEFORE]" | tee -a "$LOG"
echo "$LOCK_BEFORE" | sed 's/^/  /' | tee -a "$LOG"

# ── Web Dashboard 활성화 ──
export K6_WEB_DASHBOARD=true
export K6_WEB_DASHBOARD_OPEN=true
export K6_WEB_DASHBOARD_EXPORT="$HTML"

echo "" | tee -a "$LOG"
echo "Web Dashboard: http://127.0.0.1:5665 (자동으로 열립니다)" | tee -a "$LOG"
echo "" | tee -a "$LOG"

set +e
BASE_URL="$BASE_URL" \
RATE="$RATE" \
DURATION="$DURATION" \
RUN_ID="$RUN_ID" \
RUN_LABEL="$RUN_LABEL" \
SUMMARY_PATH="$SUMMARY" \
GIT_BRANCH="$GIT_BRANCH" \
GIT_COMMIT="$GIT_COMMIT" \
DB_INFO="MySQL $MYSQL_VERSION (max_connections=$MAX_CONN)" \
DB_ISOLATION="$DB_ISOLATION" \
"$K6_BIN" run \
  --out "json=$RAW_JSON" \
  "$ROOT/k6/trading-load.js" 2>&1 | tee -a "$LOG"
K6_EXIT=${PIPESTATUS[0]}
set -e

# ── DB lock 카운터 after ──
LOCK_AFTER="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B \
  -e "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits','Innodb_row_lock_time','Com_select','Com_update','Com_insert','Com_commit','Com_rollback');" 2>/dev/null || echo '')"
{
  echo ""
  echo "[DB counters AFTER]"
  echo "$LOCK_AFTER" | sed 's/^/  /'
  echo ""
  echo "[자산 보존 상태 확인] (correctness 는 JUnit 이 담당. 참고용)"
  curl -s "$BASE_URL/perf/state?stockCode=PERF01" || true
  echo ""
  echo "=============================================================="
  echo " 증적 파일"
  echo "   raw JSON     : $RAW_JSON"
  echo "   console log  : $LOG"
  echo "   HTML report  : $HTML"
  echo "   summary JSON : $SUMMARY"
  echo "=============================================================="
} | tee -a "$LOG"

exit $K6_EXIT
