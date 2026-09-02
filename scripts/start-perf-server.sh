#!/bin/bash
# perf 프로파일로 앱을 기동한다 (k6 부하 테스트 대상).
#
# 사용법: ./scripts/start-perf-server.sh
# 중지  : Ctrl+C
#
# 주의: 이 프로파일은 만료된 외부 연동(OAuth/KIS/S3/Sentry)을 되살리지 않는다.
#       placeholder 해석용 더미값만 넣고, 스케줄러는 비활성화한다.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

# MySQL 확인
if ! docker exec iotl-test-mysql mysql -utest_user -ptest_pass -e "SELECT 1;" >/dev/null 2>&1; then
  echo "오류: MySQL 컨테이너(iotl-test-mysql, 3307)에 접속할 수 없습니다."
  exit 1
fi

export DB_URL='jdbc:mysql://localhost:3307/test_db?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Seoul'
export DB_USERNAME=test_user
export DB_PASSWORD=test_pass
export JWT_SECRET='perf-local-only-secret-key-must-be-long-enough-for-hs256-algorithm'
# 아래는 placeholder 해석용 더미값. 스케줄러를 껐으므로 실제 호출은 없다.
export NAVER_CLIENT_ID=perf-dummy NAVER_CLIENT_SECRET=perf-dummy
export GOOGLE_CLIENT_ID=perf-dummy GOOGLE_CLIENT_SECRET=perf-dummy
export KAKAO_CLIENT_ID=perf-dummy KAKAO_CLIENT_SECRET=perf-dummy
export KIS_CLIENT_URL=http://localhost:1 KIS_CLIENT_ID=perf-dummy KIS_CLIENT_SECRET=perf-dummy
export EXCHAGE_URL=http://localhost:1
export NAVER_NEWS_CLIENT_ID=perf-dummy NAVER_NEWS_CLIENT_SECRET=perf-dummy
export SENTRY_DSN=

echo "perf 프로파일로 기동합니다 (포트 8081)..."
echo "  준비되면: curl http://localhost:8081/perf/state?stockCode=PERF01"
exec ./gradlew bootRun --args='--spring.profiles.active=perf'
