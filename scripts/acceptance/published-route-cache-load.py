#!/usr/bin/env python3
"""Probe published-route cache admission without executing business SQL.

The default GET request is intentionally sent to a POST-only published route:
the server must resolve its cached route configuration and then return the
normal method-validation response before any business query runs.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import time
import urllib.error
import urllib.request
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path


def http_get(url: str, timeout: float) -> dict[str, object]:
    started = time.perf_counter()
    try:
        request = urllib.request.Request(url, method="GET")
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return {"status": str(response.status), "latencyMs": (time.perf_counter() - started) * 1000}
    except urllib.error.HTTPError as error:
        error.close()
        return {"status": str(error.code), "latencyMs": (time.perf_counter() - started) * 1000}
    except Exception as error:  # noqa: BLE001 - the report must include connection failures
        return {"status": "error", "error": type(error).__name__, "latencyMs": (time.perf_counter() - started) * 1000}


def read_cache_status(base_url: str, timeout: float) -> dict[str, object] | None:
    try:
        request = urllib.request.Request(f"{base_url}/api/cache/published/status", method="GET")
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return json.loads(response.read().decode("utf-8"))
    except Exception:  # noqa: BLE001 - status is optional for a load probe
        return None


def percentile(values: list[float], fraction: float) -> float | None:
    if not values:
        return None
    index = max(0, min(len(values) - 1, int((len(values) - 1) * fraction)))
    return round(values[index], 2)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:18080")
    parser.add_argument("--route", default="/api/open/staff_query/qryStaff")
    parser.add_argument("--requests", type=int, default=1000)
    parser.add_argument("--concurrency", type=int, default=8)
    parser.add_argument("--timeout-seconds", type=float, default=5.0)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.requests < 1 or args.concurrency < 1:
        parser.error("--requests and --concurrency must be positive")

    base_url = args.base_url.rstrip("/")
    route_url = f"{base_url}/{args.route.lstrip('/')}"
    before = read_cache_status(base_url, args.timeout_seconds)
    started = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as executor:
        results = list(executor.map(lambda _: http_get(route_url, args.timeout_seconds), range(args.requests)))
    elapsed_ms = (time.perf_counter() - started) * 1000

    latencies = sorted(float(item["latencyMs"]) for item in results)
    status_counts = Counter(str(item["status"]) for item in results)
    report = {
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "baseUrl": base_url,
        "route": args.route,
        "requests": args.requests,
        "concurrency": args.concurrency,
        "elapsedMs": round(elapsed_ms, 2),
        "throughputPerSecond": round(args.requests / (elapsed_ms / 1000), 2) if elapsed_ms else None,
        "statusCounts": dict(sorted(status_counts.items())),
        "latencyMs": {
            "p50": percentile(latencies, 0.50),
            "p95": percentile(latencies, 0.95),
            "p99": percentile(latencies, 0.99),
            "max": round(latencies[-1], 2) if latencies else None,
        },
        "cacheStatusBefore": before,
        "cacheStatusAfter": read_cache_status(base_url, args.timeout_seconds),
        "probe": "GET method-validation; no business SQL expected",
    }
    rendered = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.output:
        args.output.write_text(rendered, encoding="utf-8")
    print(rendered, end="")


if __name__ == "__main__":
    main()
