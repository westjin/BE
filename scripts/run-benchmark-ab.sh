#!/bin/bash
# Before/After 공정 비교 러너.
#
# 사용법:
#   ./scripts/run-benchmark-ab.sh <VARIANT> <RATE> <DURATION>
#     VARIANT: base | fix-e
# 예:
#   ./scripts/run-benchmark-ab.sh base  25 120s
#   ./scripts/run-benchmark-ab.sh fix-e 25 120s
#
# 두 후보에 완전히 동일한 절차를 적용한다:
#   앱 기동 확인 -> health check -> DB reset/fixture 재생성
#   -> warm-up load(공식 metric 제외) -> 안정화 대기 -> 공식 run
set -euo pipefail

VARIANT="${1:?VARIANT 를 지정하세요 (base | fix-e)}"
RATE="${2:?RATE 를 지정하세요}"
DURATION="${3:?DURATION 을 지정하세요}"

case "$VARIANT" in
  base)  WORKDIR="/home/seojin/projects/BE-benchmark-base" ;;
  fix-e) WORKDIR="/home/seojin/projects/BE-benchmark-fix-e" ;;
  *) echo "VARIANT 는 base 또는 fix-e 여야 합니다"; exit 1 ;;
esac

BASE_URL="${BASE_URL:-http://localhost:8081}"
K6_BIN="${K6_BIN:-$HOME/.local/bin/k6}"
OUT="/home/seojin/projects/BE/docs/experiments/k6"
RUN_ID="$(date +%Y%m%d-%H%M%S)"
STAMP="ab-${VARIANT}-r${RATE}-${RUN_ID}"

mkdir -p "$OUT/raw" "$OUT/logs" "$OUT/reports" "$OUT/summaries" "$OUT/screenshots"
LOG="$OUT/logs/${STAMP}.log"

# ── 1) health check ──
echo "[1/5] health check ..." | tee "$LOG"
if ! curl -sf "$BASE_URL/perf/state?stockCode=PERF01" >/dev/null 2>&1; then
  echo "오류: $BASE_URL 에 서버가 없습니다." | tee -a "$LOG"
  echo "  먼저 실행: cd $WORKDIR && ./scripts/start-perf-server.sh" | tee -a "$LOG"
  exit 1
fi

# 실제로 이 워크트리의 서버인지 확인
SERVER_COMMIT="$(cd "$WORKDIR" && git rev-parse --short HEAD)"
echo "  대상 워크트리 : $WORKDIR (commit $SERVER_COMMIT)" | tee -a "$LOG"
echo "  주의: 서버가 이 워크트리에서 기동됐는지 직접 확인하세요." | tee -a "$LOG"

# ── 2) DB reset / fixture 재생성 ──
echo "[2/5] DB reset 및 fixture 재생성 ..." | tee -a "$LOG"
docker exec iotl-test-mysql mysql -utest_user -ptest_pass test_db -e "
  DELETE FROM trade; DELETE FROM orders; DELETE FROM holdings;
  DELETE FROM accounts; DELETE FROM users WHERE username LIKE 'perfuser%';" 2>/dev/null
curl -sf -X POST "$BASE_URL/perf/setup?users=8&stockCode=PERF01" >/dev/null
echo "  fixture 재생성 완료" | tee -a "$LOG"

# ── 3) warm-up (공식 metric 에 포함되지 않음) ──
WARMUP_RATE="${WARMUP_RATE:-25}"
WARMUP_DURATION="${WARMUP_DURATION:-45s}"
echo "[3/5] warm-up ${WARMUP_RATE} req/s x ${WARMUP_DURATION} (JIT/buffer pool/캐시 예열) ..." | tee -a "$LOG"
BASE_URL="$BASE_URL" RATE="$WARMUP_RATE" DURATION="$WARMUP_DURATION" \
  RUN_LABEL="warmup" RUN_ID="$RUN_ID" \
  SUMMARY_PATH="/tmp/k6-warmup-${RUN_ID}.json" \
  "$K6_BIN" run --quiet "/home/seojin/projects/BE/k6/trading-load.js" \
  > /dev/null 2>&1 || true
echo "  warm-up 완료 (이 요청들은 공식 metric 에 포함되지 않음)" | tee -a "$LOG"

# ── 4) warm-up 데이터 제거 후 fixture 재생성 + 안정화 대기 ──
echo "[4/5] warm-up 데이터 정리 및 안정화 대기 ..." | tee -a "$LOG"
docker exec iotl-test-mysql mysql -utest_user -ptest_pass test_db -e "
  DELETE FROM trade; DELETE FROM orders;" 2>/dev/null
curl -sf -X POST "$BASE_URL/perf/setup?users=8&stockCode=PERF01" >/dev/null
SETTLE="${SETTLE_SECONDS:-15}"
sleep "$SETTLE"
echo "  ${SETTLE}초 대기 완료" | tee -a "$LOG"

# ── 5) 공식 run ──
echo "[5/5] 공식 측정 시작: ${RATE} req/s x ${DURATION}" | tee -a "$LOG"
echo "" | tee -a "$LOG"
BASE_URL="$BASE_URL" "/home/seojin/projects/BE/scripts/run-k6-trading.sh" \
  "$RATE" "$DURATION" "ab-${VARIANT}-r${RATE}" 2>&1 | tee -a "$LOG"
