#!/usr/bin/env python3
"""k6 summary JSON 들을 모아 BEFORE-AFTER.md 를 생성한다.

원시 값을 해석하지 않고 그대로 정리한다.
BASE 는 correctness 결함이 있는 버전이므로 성능 우위로 평가하지 않는다.
"""
import json
import glob
import os
import re
import statistics
import sys

ROOT = "/home/seojin/projects/BE"
OUT = os.path.join(ROOT, "docs/experiments/k6")
SUMMARIES = os.path.join(OUT, "summaries")
REPORT = os.path.join(OUT, "BEFORE-AFTER.md")

# base-25rps-run01-69137f0-20260902-213000.json
NAME_RE = re.compile(r"^(base|fixe)-(\d+)rps-run(\d+)-([0-9a-f]+)-(\d{8}-\d{6})\.json$")


def metric(m, name, field, default="N/A"):
    try:
        v = m[name]["values"][field]
    except (KeyError, TypeError):
        return default
    if isinstance(v, float):
        return round(v, 2)
    return v


def load():
    rows = []
    for path in sorted(glob.glob(os.path.join(SUMMARIES, "*.json"))):
        mo = NAME_RE.match(os.path.basename(path))
        if not mo:
            continue
        variant, rate, rep, commit, ts = mo.groups()
        try:
            with open(path) as fh:
                d = json.load(fh)
        except Exception:
            continue
        m = d.get("metrics", {})
        rows.append({
            "variant": variant,
            "rate": int(rate),
            "rep": int(rep),
            "commit": commit,
            "ts": ts,
            "achieved_rps": metric(m, "http_reqs", "rate"),
            "http_reqs": metric(m, "http_reqs", "count"),
            "iters": metric(m, "iterations", "count"),
            "iter_rate": metric(m, "iterations", "rate"),
            "failed": metric(m, "http_req_failed", "rate"),
            "dropped": metric(m, "dropped_iterations", "count", 0),
            "p50": metric(m, "http_req_duration", "med"),
            "p95": metric(m, "http_req_duration", "p(95)"),
            "p99": metric(m, "http_req_duration", "p(99)"),
            "biz_ok": metric(m, "business_success", "count", 0),
            "biz_fail": metric(m, "business_failure", "count", 0),
            "traded": metric(m, "trade_executed", "count", 0),
            "pending": metric(m, "order_pending", "count", 0),
        })
    return rows


def med(vals):
    nums = [v for v in vals if isinstance(v, (int, float))]
    return round(statistics.median(nums), 2) if nums else "N/A"


def main():
    session = sys.argv[1] if len(sys.argv) > 1 else "N/A"
    rows = load()
    if not rows:
        print("  경고: 집계할 summary JSON 이 없습니다.")
        return

    rates = sorted({r["rate"] for r in rows})
    commits = {v: sorted({r["commit"] for r in rows if r["variant"] == v})
               for v in ("base", "fixe")}

    L = []
    L.append("# Before / After 벤치마크 결과 (k6 API-level)")
    L.append("")
    L.append(f"- session: `{session}`")
    L.append(f"- BASE commit : `{', '.join(commits.get('base') or ['N/A'])}`")
    L.append(f"- FIX-E commit: `{', '.join(commits.get('fixe') or ['N/A'])}`")
    L.append(f"- 총 공식 run : {len(rows)}")
    L.append("")
    L.append("> **해석 주의**")
    L.append("> - 이 표는 원시 측정값만 정리한 것이다. 성능 개선/악화를 해석하지 않는다.")
    L.append("> - **BASE 는 correctness 결함이 있는 버전이다**(C7 자산 보존 위반 다수).")
    L.append(">   따라서 BASE 가 빠르게 나오더라도 성능 우위로 평가하지 않는다.")
    L.append("> - production SLO 를 모르므로 절대 기준을 두지 않는다.")
    L.append(">   동일 로컬 환경에서의 상대 비교로만 사용한다.")
    L.append("> - iteration 1회 = 주문 POST 1회이므로 RATE 를 req/s 로 표기한다.")
    L.append("")
    L.append("---")
    L.append("")

    for rate in rates:
        L.append(f"## {rate} req/s")
        L.append("")
        L.append("| variant | run | achieved req/s | iters/s | http_req_failed | dropped | p50(ms) | p95(ms) | p99(ms) | business ok | trade executed |")
        L.append("|---|---|---|---|---|---|---|---|---|---|---|")
        for variant, label in (("base", "BASE"), ("fixe", "FIX-E")):
            sel = sorted([r for r in rows if r["variant"] == variant and r["rate"] == rate],
                         key=lambda r: r["rep"])
            for r in sel:
                L.append(f"| {label} | run{r['rep']:02d} | {r['achieved_rps']} | {r['iter_rate']} | "
                         f"{r['failed']} | {r['dropped']} | {r['p50']} | {r['p95']} | {r['p99']} | "
                         f"{r['biz_ok']} | {r['traded']} |")
            if sel:
                L.append(f"| **{label}** | **중앙값** | **{med([r['achieved_rps'] for r in sel])}** | "
                         f"**{med([r['iter_rate'] for r in sel])}** | "
                         f"**{med([r['failed'] for r in sel])}** | "
                         f"**{med([r['dropped'] for r in sel])}** | "
                         f"**{med([r['p50'] for r in sel])}** | "
                         f"**{med([r['p95'] for r in sel])}** | "
                         f"**{med([r['p99'] for r in sel])}** | "
                         f"**{med([r['biz_ok'] for r in sel])}** | "
                         f"**{med([r['traded'] for r in sel])}** |")
        L.append("")

    L.append("---")
    L.append("")
    L.append("## 측정 조건 (BASE / FIX-E 동일)")
    L.append("")
    L.append("| 항목 | 값 |")
    L.append("|---|---|")
    L.append("| DB | MySQL 8.0.46 (동일 인스턴스, 동일 seed) |")
    L.append("| isolation | **동일하지 않음** — 아래 별도 표 참조 |")
    L.append("| HikariCP pool | 100 (`application-perf.yml`, 양쪽 동일) |")
    L.append("| k6 script | `k6/trading-load.js` (동일 파일) |")
    L.append("| warm-up | 25 req/s x 45s, **공식 metric 제외** |")
    L.append("| fixture | 매 run 전 DB reset 후 재생성 |")
    L.append("")
    L.append("### isolation 은 두 버전이 다르다 (정정)")
    L.append("")
    L.append("| variant | placeOrder 트랜잭션 | 근거 |")
    L.append("|---|---|---|")
    L.append("| BASE | **REPEATABLE-READ** (서버 기본) | `jakarta.transaction.Transactional` — isolation 속성이 없어 서버 기본값을 따름 |")
    L.append("| FIX-E | **READ-COMMITTED** | `@Transactional(isolation = Isolation.READ_COMMITTED)` |")
    L.append("")
    L.append("실행 시점 측정(`ISOLATION_PROBE`)으로 애노테이션이 실제 JDBC 커넥션에")
    L.append("반영됨을 확인했다: RC 지정 트랜잭션 내부 `READ-COMMITTED`, 기본 트랜잭션 내부 `REPEATABLE-READ`.")
    L.append("")
    L.append("> **이 차이는 측정 오염이 아니라 최종 정합성 개선안(B2-2)의 일부다.**")
    L.append("> FIX-E 는 CAS 실패 후 최신 후보를 재조회해야 하는데, REPEATABLE-READ 에서는")
    L.append("> 스냅샷에 갇혀 이미 소비된 후보가 반복 반환된다(RepeatableReadSnapshotProbeTest 실측).")
    L.append("> 따라서 READ_COMMITTED 는 FIX-E 가 정합성을 확보하기 위한 필수 구성이며,")
    L.append("> 이를 BASE 와 동일하게 맞추면 FIX-E 의 정합성이 성립하지 않는다.")
    L.append("> 즉 **\"동일 조건\"에서 제외되는 유일한 항목이자, 개선안 자체의 구성 요소**다.")
    L.append("")
    L.append("## benchmark-only 조치 (production 아님)")
    L.append("")
    L.append("- `accounts.realized_profit`, `users.profile_image` 컬럼 ALTER")
    L.append("  (엔티티는 요구하나 `V1__init.sql` 에 없음 — BASE/FIX-E 공통 조건)")
    L.append("- `idx_orders_matching` 인덱스가 테스트 DB 에 존재 (FIX-E 의 V2)")
    L.append("  **양쪽이 동일한 DB 를 쓰므로 조건은 같다.** 다만 BASE 원본 상태는 아니다.")
    L.append("- perf 프로파일: 포트 8081, 스케줄러 비활성화, 외부 연동 더미값")
    L.append("")
    L.append("## 미측정 항목 (추정하지 않음)")
    L.append("")
    L.append("- `candidate_retry` — 응답이 재시도 횟수를 노출하지 않아 **N/A**")
    L.append("- deadlock / lock timeout errno — k6 는 HTTP 응답만 보므로 **N/A**")
    L.append("  (JUnit C4~C7 이 errno 기반으로 이미 검증)")

    with open(REPORT, "w") as fh:
        fh.write("\n".join(L) + "\n")
    print(f"  생성: {REPORT} ({len(rows)} runs)")


if __name__ == "__main__":
    main()
