"""Run controlled concurrent HTTP benchmarks of the travel endpoint."""

import argparse
import asyncio
from collections import Counter, defaultdict
from datetime import date, timedelta
import json
import math
from pathlib import Path
import statistics
from time import perf_counter

from httpx import AsyncClient, Limits, RequestError, TimeoutException

from .runner import percentile95


def workload(start):
    return [
        {"city": city, "start_date": start.isoformat(),
         "end_date": (start + timedelta(days=days - 1)).isoformat(), "travel_days": days,
         "transportation": "公共交通", "accommodation": "酒店", "preferences": ["博物馆"]}
        for city, days in (("上海", 1), ("上海", 2), ("杭州", 2), ("北京", 3))
    ]


def useful_plan(body, payload):
    if not isinstance(body, dict) or not body.get("success") or not isinstance(body.get("data"), dict):
        return False
    plan = body["data"]
    days = plan.get("days") or []
    start = date.fromisoformat(payload["start_date"])
    expected_dates = [(start + timedelta(days=i)).isoformat() for i in range(payload["travel_days"])]
    if [day["date"] for day in days] != expected_dates or plan.get("city") != payload["city"]:
        return False
    visits = [(day["date"], place.get("poi_id")) for day in days for place in day.get("attractions", [])]
    ids = [poi_id for _, poi_id in visits]
    closed = {(row["date"], row["poi_id"]) for row in plan.get("venue_notices", []) if row["kind"] == "closed"}
    return bool(ids) and all(ids) and len(ids) == len(set(ids)) and not any(visit in closed for visit in visits)


def server_timing(header):
    times = {}
    for entry in header.split(","):
        parts = entry.strip().split(";")
        for item in parts[1:]:
            name, _, value = item.strip().partition("=")
            if name == "dur":
                try:
                    duration = float(value)
                except ValueError:
                    continue
                if math.isfinite(duration) and duration >= 0:
                    times[parts[0]] = duration
    return times


async def sample(client, payload):
    start = perf_counter()
    status, stages = None, {}
    try:
        response = await client.post("/api/trip/plan", json=payload)
    except TimeoutException:
        outcome = "timeout"
    except RequestError:
        outcome = "transport_error"
    else:
        status = response.status_code
        stages = server_timing(response.headers.get("server-timing", ""))
        if status != 200:
            outcome = "http_error"
        else:
            try:
                outcome = "success" if useful_plan(response.json(), payload) else "business_failure"
            except (ValueError, TypeError, KeyError, AttributeError):
                outcome = "business_failure"
    return {"ms": (perf_counter() - start) * 1000, "outcome": outcome, "status": status,
            "stages": stages, "travel_days": payload["travel_days"], "city": payload["city"]}


async def benchmark(base_url, cases, count, concurrency, warmup, timeout):
    async with AsyncClient(base_url=base_url, timeout=timeout,
                           limits=Limits(max_connections=concurrency, max_keepalive_connections=concurrency)) as client:
        for index in range(warmup):
            await sample(client, cases[index % len(cases)])

        async def worker(offset):
            return [await sample(client, cases[index % len(cases)])
                    for index in range(offset, count, concurrency)]

        started = perf_counter()
        groups = await asyncio.gather(*(worker(slot) for slot in range(min(concurrency, count))))
        elapsed = perf_counter() - started
    rows = [row for group in groups for row in group]
    timings = [row["ms"] for row in rows]
    outcomes = Counter(row["outcome"] for row in rows)
    stages = defaultdict(list)
    for row in rows:
        for name, duration in row["stages"].items():
            stages[name].append(duration)
    return {
        "concurrency": concurrency, "requests": count, "elapsed_seconds": round(elapsed, 3),
        "outcomes": dict(outcomes), "success_rate": outcomes["success"] / count,
        "requests_per_second": round(count / elapsed, 2),
        "successful_requests_per_second": round(outcomes["success"] / elapsed, 2),
        "p50_ms": round(statistics.median(timings), 2), "p95_ms": round(percentile95(timings), 2),
        "timed_requests": sum(bool(row["stages"]) for row in rows),
        "stage_p95_ms": {name: {"samples": len(values), "ms": round(percentile95(values), 2)}
                         for name, values in sorted(stages.items())},
        "samples": rows,
    }


def markdown(runs, label):
    lines = ["# 行程 HTTP 并发压测", "", f"比较标签 {label}", "",
             "| 并发 | 请求数 | P50 ms | P95 ms | 请求/秒 | 成功请求/秒 | 超时 | 网络错误 | HTTP 错误 | 业务失败 |",
             "| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
    for run in runs:
        counts = run["outcomes"]
        lines.append(f"| {run['concurrency']} | {run['requests']} | {run['p50_ms']} | {run['p95_ms']} | "
                     f"{run['requests_per_second']} | {run['successful_requests_per_second']} | "
                     f"{counts.get('timeout', 0)} | {counts.get('transport_error', 0)} | "
                     f"{counts.get('http_error', 0)} | {counts.get('business_failure', 0)} |")
    for run in runs:
        if run["stage_p95_ms"]:
            lines += ["", f"## 并发 {run['concurrency']} 的阶段耗时",
                      "", "| 工作流节点 | 样本数 | P95 ms |", "| --- | ---: | ---: |"]
            lines.extend(f"| {name} | {row['samples']} | {row['ms']} |"
                         for name, row in run["stage_p95_ms"].items())
    return "\n".join(lines) + "\n"


async def run_all(args, cases):
    return [await benchmark(args.base_url, cases, args.requests, concurrency, args.warmup, args.timeout)
            for concurrency in args.concurrency]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--concurrency", type=int, nargs="+", default=[1, 5])
    parser.add_argument("--requests", type=int, default=20, help="Measured requests at each concurrency")
    parser.add_argument("--warmup", type=int, default=2, help="Unmeasured requests at each concurrency")
    parser.add_argument("--timeout", type=float, default=90)
    parser.add_argument("--start-date", type=date.fromisoformat, required=True)
    parser.add_argument("--label", default="unlabeled", help="Version or configuration being measured")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--markdown", type=Path)
    args = parser.parse_args()
    if args.requests < 1 or args.warmup < 0 or not math.isfinite(args.timeout) or args.timeout <= 0 or min(args.concurrency) < 1:
        parser.error("requests, concurrency and timeout must be positive; warmup may be zero")
    cases = workload(args.start_date)
    runs = asyncio.run(run_all(args, cases))
    text = markdown(runs, args.label)
    print(text, end="")
    report = {"label": args.label, "start_date": args.start_date.isoformat(),
              "warmup_per_level": args.warmup, "request_timeout_seconds": args.timeout,
              "workload": cases, "runs": runs}
    for output, content in (
        (args.output, json.dumps(report, ensure_ascii=False, indent=2) + "\n"),
        (args.markdown, text),
    ):
        if output:
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_text(content, encoding="utf-8")


if __name__ == "__main__":
    main()
