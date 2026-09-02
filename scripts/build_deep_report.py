#!/usr/bin/env python3
"""100 req/s 강화 측정(deep-*) 결과를 정리해 BEFORE-AFTER-100RPS.md 를 생성한다.

기존 BEFORE-AFTER.md 는 건드리지 않는다. 원시 값만 정리하고 해석하지 않는다.
"""
import glob
import json
import os
import re
import statistics
import sys

ROOT = "/home/seojin/projects/BE"
OUT = os.path.join(ROOT, "docs/experiments/k6")
SUMMARIES = os.path.join(OUT, "summaries")
REPORT = os.path.join(OUT, "BEFORE-AFTER-100RPS.md")

NAME_RE = re.compile(r"^deep-(base|fixe)-(\d+)rps-deep(\d+)-([0-9a-f]+)-(\d{8}-\d{6})\.json$")


def metric(m, name, field, default="N/A"):
    try:
        v = m[name]["values"][field]
    except (KeyError, TypeError):
        return default
    return round(v, 2) if isinstance(v, float) else v


def med(vals):
    nums = [v for v in vals if isinstance(v, (int, float))]
    return round(statistics.median(nums), 2) if nums else "N/A"


def spread(vals):
    nums = [v for v in vals if isinstance(v, (int, float))]
    if len(nums) < 2:
        return "N/A"
    return f"{round(min(nums), 2)} ~ {round(max(nums), 2)}"


def main():
    session = sys.argv[1] if len(sys.argv) > 1 else "N/A"
    rows = []
    for path in sorted(glob.glob(os.path.join(SUMMARIES, "deep-*.json"))):
        mo = NAME_RE.match(os.path.basename(path))
        if not mo:
            continue
        variant, rate, rep, commit, ts = mo.groups()
        try:
            d = json.load(open(path))
        except Exception:
            continue
        m = d.get("metrics", {})
        rows.append({
            "variant": variant, "rate": int(rate), "rep": int(rep),
            "commit": commit, "duration": d.get("duration", "N/A"),
            "achieved": metric(m, "http_reqs", "rate"),
            "iter_rate": metric(m, "iterations", "rate"),
            "failed": metric(m, "http_req_failed", "rate"),
            "dropped": metric(m, "dropped_iterations", "count", 0),
            "p50": metric(m, "http_req_duration", "med"),
            "p95": metric(m, "http_req_duration", "p(95)"),
            "p99": metric(m, "http_req_duration", "p(99)"),
            "max": metric(m, "http_req_duration", "max"),
            "biz_ok": metric(m, "business_success", "count", 0),
            "traded": metric(m, "trade_executed", "count", 0),
            "pending": metric(m, "order_pending", "count", 0),
        })

    if not rows:
        print("  경고: deep-*.json 이 없습니다.")
        return

    rate = rows[0]["rate"]
    duration = rows[0]["duration"]
    L = []
    L.append(f"# {rate} req/s 강화 측정 결과")
    L.append("")
    L.append(f"- session: `{session}`")
    L.append(f"- DURATION: `{duration}`, variant 당 {len([r for r in rows if r['variant']=='base'])}회")
    L.append(f"- 총 run: {len(rows)}")
    L.append("")
    L.append("> 기존 10/25/50/100 공식 결과(`BEFORE-AFTER.md`)는 재실행하지 않고 보존했다.")
    L.append("> 이 문서는 100 req/s 만 더 길게·더 많이 측정한 별도 결과다.")
    L.append("")
    L.append("> **해석 주의**: 원시 측정값만 정리한다. 성능 개선/악화를 해석하지 않는다.")
    L.append("> **BASE 는 correctness 결함이 있는 버전**이므로 성능 우위로 평가하지 않는다.")
    L.append("")
    L.append("---")
    L.append("")
    L.append("## 회차별 raw")
    L.append("")
    L.append("| variant | run | achieved req/s | http_req_failed | dropped | p50 | p95 | p99 | max | business ok | trade executed | pending |")
    L.append("|---|---|---|---|---|---|---|---|---|---|---|---|")
    for variant, label in (("base", "BASE"), ("fixe", "FIX-E")):
        sel = sorted([r for r in rows if r["variant"] == variant], key=lambda r: r["rep"])
        for r in sel:
            L.append(f"| {label} | deep{r['rep']:02d} | {r['achieved']} | {r['failed']} | {r['dropped']} | "
                     f"{r['p50']} | {r['p95']} | {r['p99']} | {r['max']} | {r['biz_ok']} | {r['traded']} | {r['pending']} |")
        if sel:
            L.append(f"| **{label}** | **중앙값** | **{med([r['achieved'] for r in sel])}** | "
                     f"**{med([r['failed'] for r in sel])}** | **{med([r['dropped'] for r in sel])}** | "
                     f"**{med([r['p50'] for r in sel])}** | **{med([r['p95'] for r in sel])}** | "
                     f"**{med([r['p99'] for r in sel])}** | **{med([r['max'] for r in sel])}** | "
                     f"**{med([r['biz_ok'] for r in sel])}** | **{med([r['traded'] for r in sel])}** | "
                     f"**{med([r['pending'] for r in sel])}** |")
            L.append(f"| {label} | (min~max) | {spread([r['achieved'] for r in sel])} | – | – | "
                     f"{spread([r['p50'] for r in sel])} | {spread([r['p95'] for r in sel])} | "
                     f"{spread([r['p99'] for r in sel])} | – | – | {spread([r['traded'] for r in sel])} | – |")
    L.append("")
    L.append("---")
    L.append("")
    L.append("## 측정 조건")
    L.append("")
    L.append("| 항목 | BASE | FIX-E |")
    L.append("|---|---|---|")
    L.append(f"| commit | `{rows[0]['commit'] if rows[0]['variant']=='base' else 'N/A'}` | "
             f"`{next((r['commit'] for r in rows if r['variant']=='fixe'), 'N/A')}` |")
    L.append("| DB | MySQL 8.0.46, 동일 인스턴스·동일 seed | 좌동 |")
    L.append("| HikariCP pool | 100 | 좌동 |")
    L.append("| k6 script | `k6/trading-load.js` (동일 파일) | 좌동 |")
    L.append("| warm-up | 25 req/s x 45s (공식 metric 제외) | 좌동 |")
    L.append("| **placeOrder isolation** | **REPEATABLE-READ** (서버 기본) | **READ-COMMITTED** |")
    L.append("")
    L.append("### isolation 이 다른 이유")
    L.append("")
    L.append("BASE 는 `jakarta.transaction.Transactional` 을 쓰며 isolation 속성이 없어")
    L.append("서버 기본값(REPEATABLE-READ)을 따른다. FIX-E 는")
    L.append("`@Transactional(isolation = Isolation.READ_COMMITTED)` 를 명시한다.")
    L.append("")
    L.append("**이 차이는 측정 오염이 아니라 최종 정합성 개선안(B2-2)의 구성 요소다.**")
    L.append("FIX-E 는 CAS 실패 후 최신 후보를 재조회해야 하는데 REPEATABLE-READ 에서는")
    L.append("스냅샷에 갇혀 소비된 후보가 반복 반환된다(실측 확인). 따라서 READ_COMMITTED 를")
    L.append("BASE 와 동일하게 되돌리면 FIX-E 의 정합성이 성립하지 않는다.")
    L.append("")
    L.append("## trade_executed 정의")
    L.append("")
    L.append("`k6/trading-load.js:133` — 응답 JSON 의 `status` 가 **`COMPLETED` 또는 `PARTIAL`** 일 때 1 증가한다.")
    L.append("`PENDING` 이면 `order_pending` 이 증가한다.")
    L.append("")
    L.append("`status` 의 출처는 `OrderResponseDto:28` → `order.getStatus()` 이며,")
    L.append("`OrderService.placeOrder:130-132` 기준 **`match()` 종료 직후 신규 주문의 상태**다.")
    L.append("즉 이 지표는 *상대 주문의 체결 여부*가 아니라 **요청한 주문 자신이 접수 시점에")
    L.append("일부라도 체결됐는가**를 센다.")

    with open(REPORT, "w") as fh:
        fh.write("\n".join(L) + "\n")
    print(f"  생성: {REPORT} ({len(rows)} runs)")


if __name__ == "__main__":
    main()
