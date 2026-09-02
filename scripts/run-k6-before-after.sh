#!/bin/bash
# ============================================================================
#  Before/After k6 벤치마크 — 완전 자동 실행
#
#  사용법:
#    ./scripts/run-k6-before-after.sh
#
#  환경변수로 조절 가능:
#    DURATION=120s   (기본 60s)  공식 측정 구간
#    RATES="10 25 50 100"        부하 단계
#    REPS=3                      RATE 당 반복 횟수
#
#  이 스크립트가 전부 자동으로 합니다:
#    commit 확인 -> harness 검증 -> MySQL reset -> fixture -> 서버 기동
#    -> health check -> warm-up -> 공식 측정 -> DB/서버 상태 기록 -> 서버 종료
#
#  사용자는 완료 후 ./scripts/open-k6-reports.sh 로 리포트만 열면 됩니다.
# ============================================================================
set -euo pipefail

ROOT="/home/seojin/projects/BE"
BASE_WT="/home/seojin/projects/BE-benchmark-base"
FIXE_WT="/home/seojin/projects/BE-benchmark-fix-e"
OUT="$ROOT/docs/experiments/k6"
K6_BIN="${K6_BIN:-$HOME/.local/bin/k6}"
PORT="${PERF_PORT:-8081}"
BASE_URL="http://localhost:$PORT"

DURATION="${DURATION:-60s}"
RATES="${RATES:-10 25 50 100}"
REPS="${REPS:-3}"
WARMUP_RATE="${WARMUP_RATE:-25}"
WARMUP_DURATION="${WARMUP_DURATION:-45s}"
SETTLE="${SETTLE_SECONDS:-15}"

SESSION="$(date +%Y%m%d-%H%M%S)"
MASTER_LOG="$OUT/logs/session-${SESSION}.log"
mkdir -p "$OUT"/{raw,logs,reports,summaries,screenshots}

log() { echo "$*" | tee -a "$MASTER_LOG"; }

cleanup() {
  # 서버가 남아 있으면 정리한다
  if [[ -n "${SERVER_PID:-}" ]]; then
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT INT TERM

# ── 사전 점검 ───────────────────────────────────────────────
log "=============================================================="
log " Before/After k6 벤치마크"
log " session: $SESSION"
log "=============================================================="

[[ -x "$K6_BIN" ]] || { log "오류: k6 를 찾을 수 없습니다 ($K6_BIN)"; exit 1; }

docker exec iotl-test-mysql mysql -utest_user -ptest_pass -e "SELECT 1;" >/dev/null 2>&1 \
  || { log "오류: MySQL 컨테이너(iotl-test-mysql)에 접속할 수 없습니다."; exit 1; }

MYSQL_VER="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e 'SELECT VERSION();' 2>/dev/null | tail -1)"
DB_ISO="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e 'SELECT @@transaction_isolation;' 2>/dev/null | tail -1)"
MAX_CONN="$(docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e "SHOW VARIABLES LIKE 'max_connections';" 2>/dev/null | awk '{print $2}' | tail -1)"

BASE_COMMIT="$(git -C "$BASE_WT" rev-parse --short HEAD)"
FIXE_COMMIT="$(git -C "$FIXE_WT" rev-parse --short HEAD)"

log " MySQL          : $MYSQL_VER (isolation=$DB_ISO, max_connections=$MAX_CONN)"
log " k6             : $($K6_BIN version)"
log " BASE  commit   : $BASE_COMMIT  ($BASE_WT)"
log " FIX-E commit   : $FIXE_COMMIT  ($FIXE_WT)"
log " DURATION       : $DURATION"
log " RATES          : $RATES"
log " REPS           : $REPS"
log " warm-up        : ${WARMUP_RATE} req/s x ${WARMUP_DURATION} (공식 metric 제외)"
log "=============================================================="

# ── 안전장치: BASE 에 거래 로직 변경이 섞이지 않았는지 검증 ──
log ""
log "[안전장치] BASE 워크트리의 거래 로직이 원본과 동일한지 검증 ..."
DIRTY="$(git -C "$BASE_WT" diff --name-only "$BASE_COMMIT" -- \
  src/main/java/com/example/iotl/service src/main/java/com/example/iotl/repository \
  src/main/java/com/example/iotl/entity src/main/java/com/example/iotl/controller \
  src/main/resources/db 2>/dev/null || true)"
if [[ -n "$DIRTY" ]]; then
  log "오류: BASE 워크트리에 거래 로직 변경이 있습니다:"
  log "$DIRTY"
  exit 1
fi
log "  OK — BASE 거래 로직 무변경 (harness 는 전부 untracked 신규 파일)"

# 총 실행 수 안내
NUM_RATES=$(echo $RATES | wc -w)
TOTAL_RUNS=$(( NUM_RATES * REPS * 2 ))
log ""
log "총 공식 run: $TOTAL_RUNS 회 (variant 2 x rate $NUM_RATES x reps $REPS)"
log ""

# ── 함수: 서버 기동 + health check ──────────────────────────
start_server() {
  local wt="$1" variant="$2"
  log "  [$variant] 서버 기동 중 ..."
  ( cd "$wt" && setsid nohup ./scripts/start-perf-server.sh > "/tmp/k6-server-${variant}-${SESSION}.log" 2>&1 < /dev/null & echo $! > "/tmp/k6-server-${variant}.pid" )
  sleep 3
  SERVER_PID="$(cat "/tmp/k6-server-${variant}.pid" 2>/dev/null || echo '')"

  local ok=0
  for i in $(seq 1 60); do
    sleep 3
    if curl -sf "$BASE_URL/perf/state?stockCode=PERF01" >/dev/null 2>&1; then ok=1; break; fi
  done
  if [[ $ok -ne 1 ]]; then
    log "  오류: [$variant] 서버 health check 실패. k6 를 실행하지 않습니다."
    log "  서버 로그: /tmp/k6-server-${variant}-${SESSION}.log"
    tail -20 "/tmp/k6-server-${variant}-${SESSION}.log" | tee -a "$MASTER_LOG" || true
    exit 1
  fi
  log "  [$variant] health check OK"
}

stop_server() {
  local variant="$1"
  log "  [$variant] 서버 종료 ..."
  pkill -f "IotlApplication" 2>/dev/null || true
  pkill -f "bootRun" 2>/dev/null || true
  SERVER_PID=""
  sleep 5
}

reset_db() {
  docker exec iotl-test-mysql mysql -utest_user -ptest_pass test_db -e "
    DELETE FROM trade; DELETE FROM orders; DELETE FROM holdings;
    DELETE FROM accounts; DELETE FROM users WHERE username LIKE 'perfuser%';" 2>/dev/null \
    || { log "  오류: DB reset 실패. k6 를 실행하지 않습니다."; exit 1; }
}

make_fixture() {
  curl -sf -X POST "$BASE_URL/perf/setup?users=8&stockCode=PERF01" >/dev/null \
    || { log "  오류: fixture 생성 실패. k6 를 실행하지 않습니다."; exit 1; }
}

db_counters() {
  docker exec iotl-test-mysql mysql -utest_user -ptest_pass -N -B -e "
    SHOW GLOBAL STATUS WHERE Variable_name IN
    ('Innodb_row_lock_waits','Innodb_row_lock_time','Com_select','Com_update',
     'Com_insert','Com_commit','Com_rollback');" 2>/dev/null | tr '\t' '=' | tr '\n' ' '
}

# ── 함수: 한 variant 전체 측정 ──────────────────────────────
run_variant() {
  local wt="$1" variant="$2" commit="$3"
  log ""
  log "############################################################"
  log "# $variant (commit $commit)"
  log "############################################################"

  start_server "$wt" "$variant"

  for rate in $RATES; do
    for rep in $(seq 1 "$REPS"); do
      local repz; repz=$(printf "run%02d" "$rep")
      local ts; ts="$(date +%Y%m%d-%H%M%S)"
      local stamp="${variant}-${rate}rps-${repz}-${commit}-${ts}"

      log ""
      log "── [$variant] ${rate} req/s ${repz} ──────────────────────"

      # 1) DB reset + fixture
      reset_db
      make_fixture

      # 2) warm-up (공식 metric 에 포함되지 않음: /tmp 로만 저장)
      log "   warm-up ${WARMUP_RATE} req/s x ${WARMUP_DURATION} ..."
      BASE_URL="$BASE_URL" RATE="$WARMUP_RATE" DURATION="$WARMUP_DURATION" \
        RUN_LABEL="warmup" RUN_ID="$ts" \
        SUMMARY_PATH="/tmp/k6-warmup-${stamp}.json" \
        "$K6_BIN" run --quiet "$ROOT/k6/trading-load.js" >/dev/null 2>&1 || true

      # 3) warm-up 흔적 제거 + fixture 재생성 + 안정화
      reset_db
      make_fixture
      sleep "$SETTLE"

      # 4) 공식 측정
      local RAW="$OUT/raw/${stamp}.json"
      local LOG_F="$OUT/logs/${stamp}.log"
      local HTML="$OUT/reports/${stamp}.html"
      local SUM="$OUT/summaries/${stamp}.json"

      # 기존 결과 overwrite 금지
      for f in "$RAW" "$LOG_F" "$HTML" "$SUM"; do
        [[ -e "$f" ]] && { log "   오류: 기존 결과가 존재합니다: $f"; exit 1; }
      done

      local BEFORE_C; BEFORE_C="$(db_counters)"

      log "   공식 측정 ${rate} req/s x ${DURATION} ..."
      set +e
      K6_WEB_DASHBOARD=true \
      K6_WEB_DASHBOARD_EXPORT="$HTML" \
      BASE_URL="$BASE_URL" RATE="$rate" DURATION="$DURATION" \
      RUN_ID="$ts" RUN_LABEL="${variant}-${rate}rps-${repz}" \
      SUMMARY_PATH="$SUM" \
      GIT_BRANCH="$variant" GIT_COMMIT="$commit" \
      DB_INFO="MySQL $MYSQL_VER (max_connections=$MAX_CONN)" \
      DB_ISOLATION="$DB_ISO" \
        "$K6_BIN" run --out "json=$RAW" "$ROOT/k6/trading-load.js" > "$LOG_F" 2>&1
      local rc=$?
      set -e

      local AFTER_C; AFTER_C="$(db_counters)"
      {
        echo ""
        echo "[DB counters BEFORE] $BEFORE_C"
        echo "[DB counters AFTER ] $AFTER_C"
        echo "[perf state] $(curl -s "$BASE_URL/perf/state?stockCode=PERF01" || echo N/A)"
        echo "[variant] $variant  [commit] $commit  [rate] $rate  [rep] $rep"
        echo "[duration] $DURATION  [isolation] $DB_ISO"
      } >> "$LOG_F"

      grep -E "http_reqs |http_req_failed |http_req_duration p50|http_req_duration p95|http_req_duration p99|dropped_iterations|business_success|trade_executed" "$LOG_F" \
        | sed 's/^/     /' | tee -a "$MASTER_LOG" || true
      log "   저장: ${stamp}.{json,log,html}"
    done
  done

  stop_server "$variant"
}

# ── 실행: BASE -> FIX-E ─────────────────────────────────────
run_variant "$BASE_WT" "base"  "$BASE_COMMIT"
run_variant "$FIXE_WT" "fixe"  "$FIXE_COMMIT"

# ── 비교 보고서 자동 생성 ───────────────────────────────────
log ""
log "비교 보고서 생성 중 ..."
python3 "$ROOT/scripts/build_before_after_report.py" "$SESSION" 2>&1 | tee -a "$MASTER_LOG"

log ""
log "=============================================================="
log " 완료. 다음 명령으로 리포트를 여세요:"
log "   ./scripts/open-k6-reports.sh"
log "=============================================================="
