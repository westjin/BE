#!/bin/bash
# 실험 실행 래퍼. 재현에 필요한 컨텍스트를 시스템 프로퍼티로 주입한다.
# 사용법: ./run-experiment.sh <branch> <variant-label> [pool_size]
set -e
BRANCH="$1"; VARIANT="$2"; POOL="${3:-120}"
git checkout -q "$BRANCH"
COMMIT=$(git rev-parse --short HEAD)
# isolation 은 코드에서 읽지 않고 브랜치별로 명시 주입한다(추정 금지).
if git grep -q "Isolation.READ_COMMITTED" -- src/main/java 2>/dev/null; then
  ISO="READ_COMMITTED(placeOrder only)"
else
  ISO="REPEATABLE_READ(server default)"
fi
echo "=== $VARIANT | branch=$BRANCH commit=$COMMIT pool=$POOL isolation=$ISO ==="
BENCH_POOL_SIZE="$POOL" ./gradlew test \
  --tests 'com.example.iotl.trading.CorrectnessTest' \
  --tests 'com.example.iotl.trading.CasRollbackTest' \
  --tests 'com.example.iotl.trading.TradingBenchmarkTest' \
  --rerun-tasks \
  -Dbench.variant="$VARIANT" \
  -Dbench.branch="$BRANCH" \
  -Dbench.commit="$COMMIT" \
  -Dbench.pool="$POOL" \
  -Dbench.isolation="$ISO" \
  2>&1 | grep -vE "Hibernate:|🟢" | grep -E "PASSED|FAILED|tests completed" || true
