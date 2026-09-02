#!/bin/bash
# ============================================================================
#  100 req/s 강화 측정 (DURATION=120s, variant 당 5회)
#
#  사용법:
#    ./scripts/run-k6-100rps-deep.sh
#
#  기존 10/25/50/100 공식 결과는 재실행하지 않고 그대로 보존합니다.
#  이 스크립트는 100 req/s 만 더 길게(120s), 더 많이(5회) 측정합니다.
#
#  파일명 접두사가 다르므로(deep-) 기존 raw 결과를 덮어쓰지 않습니다.
# ============================================================================
set -euo pipefail

ROOT="/home/seojin/projects/BE"
BASE_WT="/home/seojin/projects/BE-benchmark-base"
FIXE_WT="/home/seojin/projects/BE-benchmark-fix-e"
OUT="$ROOT/docs/experiments/k6"
K6_BIN="${K6_BIN:-$HOME/.local/bin/k6}"
PORT="${PERF_PORT:-8081}"
BASE_URL="http://localhost:$PORT"

RATE="${RATE:-100}"
DURATION="${DURATION:-120s}"
REPS="${REPS:-5}"
WARMUP_RATE="${WARMUP_RATE:-25}"
WARMUP_DURATION="${WARMUP_DURATION:-45s}"
SETTLE="${SETTLE_SECONDS:-15}"

SESSION="$(date +%Y%m%d-%H%M%S)"
MASTER_LOG="$OUT/logs/deep-session-${SESSION}.log"
mkdir -p "$OUT"/{raw,logs,reports,summaries,screenshots}

log() { echo "$*" | tee -a "$MASTER_LOG"; }
cleanup() { [[ -n "${SERVER_PID:-}" ]] && { kill "$SERVER_PID" 2>/dev/null || true; }; }
trap cleanup EXIT INT TERM

log "=============================================================="
log " 100 req/s 강화 측정 (DURATION=$DURATION, variant 당 ${REPS}회)"
log " session: $SESSION"
log "=============================================================="

[[ -x "$K6_BIN" ]] || { log "오류: k6 없음 ($K6_BIN)"; exit 1; }
docker exec iotl-test-mysql mysql -utest_user -ptest_pass -e "SELECT 1;" >/dev/null 2>&1 \
  || { log "오류: MySQL 접속 불가"; exit 1; }

MYSQL_VER="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e 'SELECT VERSION();' 2>/dev/null | tail -1)"
DB_ISO="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e 'SELECT @@transaction_isolation;' 2>/dev/null | tail -1)"
MAX_CONN="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e "SHOW VARIABLES LIKE 'max_connections';" 2>/dev/null | awk '{print $2}' | tail -1)"
BASE_COMMIT="$(git -C "$BASE_WT" rev-parse --short HEAD)"
FIXE_COMMIT="$(git -C "$FIXE_WT" rev-parse --short HEAD)"

log " MySQL    : $MYSQL_VER (서버 기본 isolation=$DB_ISO, max_connections=$MAX_CONN)"
log " BASE     : $BASE_COMMIT (placeOrder = jakarta @Transactional -> 서버 기본 REPEATABLE-READ)"
log " FIX-E    : $FIXE_COMMIT (placeOrder = @Transactional(READ_COMMITTED))"
log " 총 run   : $((REPS * 2)) 회"
log "=============================================================="

# BASE 거래 로직 무변경 검증
DIRTY="$(git -C "$BASE_WT" diff --name-only "$BASE_COMMIT" -- \
  src/main/java/com/example/iotl/service src/main/java/com/example/iotl/repository \
  src/main/java/com/example/iotl/entity src/main/java/com/example/iotl/controller \
  src/main/resources/db 2>/dev/null || true)"
[[ -n "$DIRTY" ]] && { log "오류: BASE 거래 로직 변경 감지:"; log "$DIRTY"; exit 1; }
log "[안전장치] BASE 거래 로직 무변경 확인"

start_server() {
  local wt="$1" variant="$2"
  log "  [$variant] 서버 기동 ..."
  ( cd "$wt" && setsid nohup ./scripts/start-perf-server.sh > "/tmp/k6deep-${variant}-${SESSION}.log" 2>&1 < /dev/null & echo $! > "/tmp/k6deep-${variant}.pid" )
  sleep 3
  SERVER_PID="$(cat "/tmp/k6deep-${variant}.pid" 2>/dev/null || echo '')"
  for i in $(seq 1 60); do
    sleep 3
    curl -sf "$BASE_URL/perf/state?stockCode=PERF01" >/dev/null 2>&1 && { log "  [$variant] health check OK"; return 0; }
  done
  log "  오류: [$variant] health check 실패 -> k6 실행하지 않음"
  tail -20 "/tmp/k6deep-${variant}-${SESSION}.log" | tee -a "$MASTER_LOG" || true
  exit 1
}

stop_server() {
  log "  [$1] 서버 종료 ..."
  pkill -f "IotlApplication" 2>/dev/null || true
  pkill -f "bootRun" 2>/dev/null || true
  SERVER_PID=""; sleep 5
}

reset_db() {
  docker exec iotl-test-mysql mysql -utest_user -ptest_pass test_db -e "
    DELETE FROM trade; DELETE FROM orders; DELETE FROM holdings;
    DELETE FROM accounts; DELETE FROM users WHERE username LIKE 'perfuser%';" 2>/dev/null \
    || { log "  오류: DB reset 실패 -> k6 실행하지 않음"; exit 1; }
}
make_fixture() {
  curl -sf -X POST "$BASE_URL/perf/setup?users=8&stockCode=PERF01" >/dev/null \
    || { log "  오류: fixture 실패 -> k6 실행하지 않음"; exit 1; }
}
db_counters() {
  docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e "
    SHOW GLOBAL STATUS WHERE Variable_name IN
    ('Innodb_row_lock_waits','Innodb_row_lock_time','Com_select','Com_update',
     'Com_insert','Com_commit','Com_rollback');" 2>/dev/null | tr '\t' '=' | tr '\n' ' '
}

run_variant() {
  local wt="$1" variant="$2" commit="$3"
  log ""
  log "############ $variant (commit $commit) ############"
  start_server "$wt" "$variant"

  for rep in $(seq 1 "$REPS"); do
    local repz; repz=$(printf "deep%02d" "$rep")
    local ts; ts="$(date +%Y%m%d-%H%M%S)"
    # 접두사 deep- 로 기존 결과와 파일명 충돌을 피한다
    local stamp="deep-${variant}-${RATE}rps-${repz}-${commit}-${ts}"

    log ""
    log "── [$variant] ${RATE} req/s ${repz} (${DURATION}) ──"
    reset_db; make_fixture

    log "   warm-up ..."
    BASE_URL="$BASE_URL" RATE="$WARMUP_RATE" DURATION="$WARMUP_DURATION" \
      RUN_LABEL="warmup" RUN_ID="$ts" SUMMARY_PATH="/tmp/k6-warmup-${stamp}.json" \
      "$K6_BIN" run --quiet "$ROOT/k6/trading-load.js" >/dev/null 2>&1 || true

    reset_db; make_fixture; sleep "$SETTLE"

    local RAW="$OUT/raw/${stamp}.json"
    local LOG_F="$OUT/logs/${stamp}.log"
    local HTML="$OUT/reports/${stamp}.html"
    local SUM="$OUT/summaries/${stamp}.json"
    for f in "$RAW" "$LOG_F" "$HTML" "$SUM"; do
      [[ -e "$f" ]] && { log "   오류: 기존 결과 존재: $f"; exit 1; }
    done

    local BEFORE_C; BEFORE_C="$(db_counters)"
    log "   공식 측정 ${RATE} req/s x ${DURATION} ..."
    set +e
    K6_WEB_DASHBOARD=true K6_WEB_DASHBOARD_EXPORT="$HTML" \
    BASE_URL="$BASE_URL" RATE="$RATE" DURATION="$DURATION" \
    RUN_ID="$ts" RUN_LABEL="deep-${variant}-${RATE}rps-${repz}" \
    SUMMARY_PATH="$SUM" GIT_BRANCH="$variant" GIT_COMMIT="$commit" \
    DB_INFO="MySQL $MYSQL_VER (max_connections=$MAX_CONN)" DB_ISOLATION="$DB_ISO" \
      "$K6_BIN" run --out "json=$RAW" "$ROOT/k6/trading-load.js" > "$LOG_F" 2>&1
    set -e
    local AFTER_C; AFTER_C="$(db_counters)"
    {
      echo ""; echo "[DB counters BEFORE] $BEFORE_C"; echo "[DB counters AFTER ] $AFTER_C"
      echo "[perf state] $(curl -s "$BASE_URL/perf/state?stockCode=PERF01" || echo N/A)"
      echo "[variant] $variant [commit] $commit [rate] $RATE [rep] $rep [duration] $DURATION"
    } >> "$LOG_F"

    grep -E "http_reqs |http_req_failed |http_req_duration p50|http_req_duration p95|http_req_duration p99|dropped_iterations|business_success|trade_executed" "$LOG_F" \
      | sed 's/^/     /' | tee -a "$MASTER_LOG" || true
  done

  stop_server "$variant"
}

run_variant "$BASE_WT" "base" "$BASE_COMMIT"
run_variant "$FIXE_WT" "fixe" "$FIXE_COMMIT"

log ""
log "심화 결과 보고서 생성 ..."
python3 "$ROOT/scripts/build_deep_report.py" "$SESSION" 2>&1 | tee -a "$MASTER_LOG"
log ""
log "=============================================================="
log " 완료. 리포트: ./scripts/open-k6-reports.sh"
log "=============================================================="
