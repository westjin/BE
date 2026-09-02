#!/bin/bash
# ============================================================================
#  포트폴리오 캡처용 k6 HTML 리포트 열기
#
#  사용법:
#    ./scripts/open-k6-reports.sh
#
#  각 (variant, rate) 조합의 대표 리포트(run01)를 Windows 브라우저에서 순서대로 엽니다.
#  자동 열기가 안 되면 정확한 경로를 출력합니다.
# ============================================================================
set -uo pipefail

ROOT="/home/seojin/projects/BE"
REPORTS="$ROOT/docs/experiments/k6/reports"
GUIDE="$ROOT/docs/experiments/k6/SCREENSHOT-GUIDE.md"

# 캡처 권장 순서: rate 별로 BASE -> FIX-E 를 나란히 본다
ORDER=(
  "base 25"  "fixe 25"
  "base 50"  "fixe 50"
  "base 100" "fixe 100"
  "base 10"  "fixe 10"
)

open_win() {
  local path="$1"
  if command -v wslpath >/dev/null 2>&1 && command -v explorer.exe >/dev/null 2>&1; then
    local winpath; winpath="$(wslpath -w "$path" 2>/dev/null || true)"
    if [[ -n "$winpath" ]]; then
      explorer.exe "$winpath" >/dev/null 2>&1
      return 0
    fi
  fi
  return 1
}

echo "=============================================================="
echo " k6 HTML 리포트 열기 (포트폴리오 캡처용)"
echo "=============================================================="

if [[ ! -d "$REPORTS" ]]; then
  echo "오류: 리포트 디렉터리가 없습니다: $REPORTS"
  echo "  먼저 실행: ./scripts/run-k6-before-after.sh"
  exit 1
fi

FOUND=0
IDX=0
declare -a PATHS

for pair in "${ORDER[@]}"; do
  read -r variant rate <<< "$pair"
  # 해당 조합의 run01 우선, 없으면 가장 최근 것
  f="$(ls -1t "$REPORTS"/${variant}-${rate}rps-run01-*.html 2>/dev/null | head -1)"
  [[ -z "$f" ]] && f="$(ls -1t "$REPORTS"/${variant}-${rate}rps-*.html 2>/dev/null | head -1)"
  if [[ -n "$f" && -e "$f" ]]; then
    IDX=$((IDX+1))
    FOUND=$((FOUND+1))
    PATHS+=("$f")
    label="$([[ $variant == base ]] && echo 'BASE ' || echo 'FIX-E')"
    echo ""
    echo "[$IDX] ${label} ${rate} req/s"
    echo "     $f"
    if open_win "$f"; then
      echo "     -> Windows 브라우저에서 열었습니다."
    else
      echo "     -> 자동 열기 실패. 아래 Windows 경로를 브라우저에 붙여넣으세요:"
      echo "        $(wslpath -w "$f" 2>/dev/null || echo "$f")"
    fi
    sleep 2
  fi
done

echo ""
echo "=============================================================="
if [[ $FOUND -eq 0 ]]; then
  echo " 리포트를 찾지 못했습니다."
  echo " 먼저 실행: ./scripts/run-k6-before-after.sh"
  echo ""
  echo " 참고: HTML 리포트는 실행이 너무 짧으면 생성되지 않습니다"
  echo "       (k6: 'test run was short, report generation was skipped')."
  echo "       DURATION 을 60s 이상으로 두세요."
else
  echo " 총 ${FOUND}개 리포트를 열었습니다."
  echo ""
  echo " 무엇을 캡처할지: $GUIDE"
  echo ""
  echo " 리포트 폴더 (탐색기로 열기):"
  echo "   $(wslpath -w "$REPORTS" 2>/dev/null || echo "$REPORTS")"
fi
echo "=============================================================="
