#!/usr/bin/env python3
"""调用日志第 4 批：经后端 HTTP 接口测日志查询耗时（含 JSON 序列化与网络往返）。

数据由 fill-history.sql 灌入：接口 ID 为 md5('ep' || n) 的 UUID 形式，n=0 最热（约 17%），n 越大越冷。
每项查询连续执行 --repeat 次，报告最快 / 中位 / 最慢毫秒数与返回条数，第一次通常是冷缓存。

  python3 -I query-bench.py --base http://127.0.0.1:28081 --day 2026-10-22 --payload-day 2026-10-23 --out result.json
"""

from __future__ import annotations

import argparse
import hashlib
import json
import statistics
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import date, timedelta


def endpoint_id(n: int) -> str:
    return str(uuid.UUID(hashlib.md5(f"ep{n}".encode()).hexdigest()))


def get(base: str, path: str, params: dict[str, object]) -> tuple[int, dict, float]:
    url = f"{base}{path}?{urllib.parse.urlencode({k: v for k, v in params.items() if v is not None})}"
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(url, timeout=60) as response:
            body = json.loads(response.read())
            status = response.status
    except urllib.error.HTTPError as error:
        body = json.loads(error.read() or b"{}")
        status = error.code
    return status, body, (time.perf_counter() - started) * 1000


def bench(base: str, name: str, target_ms: float | None, path: str, params: dict[str, object], repeat: int) -> dict:
    timings, last = [], None
    for _ in range(repeat):
        status, body, ms = get(base, path, params)
        timings.append(ms)
        last = (status, body)
    status, body = last
    items = body.get("items")
    result = {
        "name": name,
        "targetMs": target_ms,
        "status": status,
        "firstMs": round(timings[0], 1),
        "minMs": round(min(timings), 1),
        "medianMs": round(statistics.median(timings), 1),
        "maxMs": round(max(timings), 1),
        "items": len(items) if isinstance(items, list) else None,
        "total": body.get("total"),
        "totalCapped": body.get("totalCapped"),
        "params": params,
    }
    if status >= 400:
        result["error"] = body.get("message") or body.get("code")
    verdict = "" if target_ms is None else ("PASS" if result["medianMs"] < target_ms else "FAIL")
    print(f"{verdict:4} {name}: first {result['firstMs']} / median {result['medianMs']} / max {result['maxMs']} ms, "
          f"status {status}, items {result['items']}, total {result['total']}{' (capped)' if result['totalCapped'] else ''}"
          + (f", error {result['error']}" if 'error' in result else ""))
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default="http://127.0.0.1:28081")
    parser.add_argument("--day", required=True, help="一个灌满的整天（小报文），列表与定位用")
    parser.add_argument("--payload-day", required=True, help="报文为真实大小的那一天，关键词检索与详情用")
    parser.add_argument("--repeat", type=int, default=5)
    parser.add_argument("--out")
    args = parser.parse_args()
    base, repeat = args.base, args.repeat
    day = date.fromisoformat(args.day)
    pday = date.fromisoformat(args.payload_day)
    tz = "+08:00"
    full_day = {"startTime": f"{day}T00:00:00{tz}", "endTime": f"{day + timedelta(days=1)}T00:00:00{tz}"}
    across = {"startTime": f"{day}T12:00:00{tz}", "endTime": f"{day + timedelta(days=1)}T12:00:00{tz}"}
    hot, warm, cold = endpoint_id(0), endpoint_id(60), endpoint_id(199)
    logs = "/api/admin/call-logs"

    # 取样：--day 之前 2–3 天里的 requestId、errorId（灌数需覆盖这几天）；报文那天热点接口的一条调用及其报文片段。
    _, sample, _ = get(base, logs, {"startTime": f"{day - timedelta(days=3)}T10:00:00{tz}", "endTime": f"{day - timedelta(days=3)}T11:00:00{tz}", "limit": 50})
    request_id = sample["items"][17]["requestId"]
    _, failed, _ = get(base, logs, {"startTime": f"{day - timedelta(days=2)}T00:00:00{tz}", "endTime": f"{day - timedelta(days=2)}T12:00:00{tz}", "httpStatus": 500, "limit": 5})
    error_id = failed["items"][0]["errorId"]
    hour = {"startTime": f"{pday}T15:00:00{tz}", "endTime": f"{pday}T16:00:00{tz}"}
    _, in_hour, _ = get(base, logs, {**hour, "endpointId": hot, "limit": 5})
    probe = in_hour["items"][2]
    _, detail, _ = get(base, f"{logs}/{probe['id']}", {"at": probe["at"]})
    request_text = json.dumps(detail.get("requestParams") or detail.get("requestPreview"))
    keyword = request_text[request_text.index('"remark"') + 20:][:12] if '"remark"' in request_text else "ORG-0"
    _, large, _ = get(base, "/api/admin/call-logs/stats", {"startTime": f"{pday}T00:00:00{tz}", "endTime": f"{pday + timedelta(days=1)}T00:00:00{tz}"})

    results = []
    run = lambda name, target, params, path=logs: results.append(bench(base, name, target, path, params, repeat))  # noqa: E731
    print(f"取样：requestId {request_id}，errorId {error_id}，关键词 {keyword}")

    run("按接口查一整天第一页（热点接口）", 300, {**full_day, "endpointId": hot, "limit": 20})
    run("按接口查一整天第一页（中等接口）", 300, {**full_day, "endpointId": warm, "limit": 20})
    run("按接口查一整天第一页（冷门接口）", 300, {**full_day, "endpointId": cold, "limit": 20})
    run("按接口查跨两个分区 24 小时第一页（热点接口）", 300, {**across, "endpointId": hot, "limit": 20})
    run("不筛接口查跨分区 24 小时第一页", 300, {**across, "limit": 20})
    run("按应用查一整天第一页", 300, {**full_day, "appId": str(uuid.UUID(hashlib.md5(b"app0").hexdigest())), "limit": 20})
    run("按状态码 500 查一整天第一页", 300, {**full_day, "httpStatus": 500, "limit": 20})
    run("默认最近 24 小时第一页（不传时间）", 300, {"limit": 20})
    run("按接口查一整天第 500 页（offset 9980）", None, {**full_day, "endpointId": hot, "limit": 20, "offset": 9980})
    run("按 requestId 跨 60 天定位", 200, {"lookup": request_id})
    run("按 errorId 跨 60 天定位", 200, {"lookup": error_id})
    run("按 requestId 定位（不存在，查遍 60 个分区）", 200, {"lookup": "00000000-0000-0000-0000-000000000000"})
    run("指定接口 1 小时入参关键词（能命中）", 5000, {**hour, "endpointId": hot, "requestKeyword": keyword, "limit": 20})
    run("指定接口 1 小时入参关键词（无命中，扫完整小时）", 5000, {**hour, "endpointId": hot, "requestKeyword": "zz-no-such-text", "limit": 20})
    run("指定接口 1 小时出参关键词（无命中，扫完整小时）", 5000, {**hour, "endpointId": hot, "responseKeyword": "zz-no-such-text", "limit": 20})
    run("指定接口 24 小时入参关键词（无命中，上限范围）", None, {"startTime": f"{pday}T00:00:00{tz}", "endTime": f"{pday + timedelta(days=1)}T00:00:00{tz}", "endpointId": hot, "requestKeyword": "zz-no-such-text", "limit": 20})
    run("不指定接口 1 小时入参关键词（无命中，上限范围）", None, {**hour, "requestKeyword": "zz-no-such-text", "limit": 20})
    run("详情（真实报文）", None, {"at": probe["at"]}, f"{logs}/{probe['id']}")
    run("大报文统计（报文那天整天）", None, {"startTime": f"{pday}T00:00:00{tz}", "endTime": f"{pday + timedelta(days=1)}T00:00:00{tz}"}, "/api/admin/call-logs/stats")

    if args.out:
        with open(args.out, "w", encoding="utf-8") as handle:
            json.dump({"samples": {"requestId": request_id, "errorId": error_id, "keyword": keyword,
                                   "largeStats": large.get("items", large)[:3] if isinstance(large.get("items", large), list) else None},
                       "results": results}, handle, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    main()
