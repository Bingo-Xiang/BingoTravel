"""Run and compare trip API evaluations with a versioned dataset."""

import argparse
from contextlib import closing, redirect_stdout
from datetime import date, timedelta
import hashlib
import io
import json
import math
from pathlib import Path
import re
from statistics import median
import subprocess
from time import perf_counter
from unittest.mock import patch

import httpx


DATASET = Path(__file__).with_name("cases.json")
FAULT_CASES = {"poi_empty", "hotel_empty", "weather_timeout", "weather_partial",
               "invalid_draft", "unknown_poi", "duplicate_poi"}
BUDGET_FIELDS = ("total_attractions", "total_hotels", "total_meals", "total_transportation")


def request_for(case, start):
    days = case.get("days", 2)
    end = start + timedelta(days=-1 if case.get("scenario") == "reversed_dates" else days - 1)
    return {
        "city": case["city"], "start_date": start.isoformat(), "end_date": end.isoformat(),
        "travel_days": days, "transportation": "公共交通", "accommodation": "经济型酒店",
        "preferences": case.get("preferences", []), "free_text_input": "",
    }


def known_location(place):
    location = place.get("location") or {}
    lon, lat = location.get("longitude"), location.get("latitude")
    return isinstance(lon, (float, int)) and isinstance(lat, (float, int)) and (
        -180 <= lon <= 180 and -90 <= lat <= 90 and (lon, lat) != (0, 0)
    )


def score(response, case, payload, replay):
    expected = case.get("status", 200)
    if response.status_code != expected:
        return {"http_status": False}
    if expected != 200:
        return {"http_status": True}
    body = response.json()
    if not isinstance(body, dict):
        return {"http_status": True, "response_contract": False}
    plan = body.get("data")
    if not body.get("success") or not isinstance(plan, dict):
        return {"http_status": True, "response_contract": False}
    days = plan.get("days") or []
    weather = plan.get("weather_info") or []
    places = [place for day in days for place in day.get("attractions", [])]
    ids = [place.get("poi_id") or place.get("name") for place in places]
    dates = [(date.fromisoformat(payload["start_date"]) + timedelta(days=i)).isoformat()
             for i in range(payload["travel_days"])]
    source_places = {place["poi_id"]: place for place in replay.attractions()} if replay else None
    no_forecast = {"", "以实时天气为准", "待确认", "预报待确认"}
    readable_forecasts = [row for row in weather if row.get("day_weather", "") not in no_forecast]
    budget = plan.get("budget") or {}
    observed = {
        "dates": [row.get("date") for row in days] == dates
                 and [row.get("date") for row in weather] == dates,
        "grounded": all(
            known_location(place) and
            (source_places is None or (point := source_places.get(place.get("poi_id"))) is not None
             and place.get("name") == point["name"] and place["location"] == point["location"])
            for place in places
        ) if replay else all(known_location(place) and bool(place.get("poi_id"))
                             and not re.search(r"景点\s*\d+$", place.get("name", ""))
                             for place in places),
        "unique": len(ids) == len(set(ids)),
        "budget": all(isinstance(budget.get(key), int) and budget[key] >= 0 for key in BUDGET_FIELDS)
                  and budget.get("total") == sum((budget.get(key) or 0) for key in BUDGET_FIELDS),
        "has_attractions": bool(places),
        "no_attractions": not places,
        "has_hotel": bool(days) and all(day.get("hotel") for day in days),
        "no_hotel": all(not day.get("hotel") for day in days),
        "partial_weather": len(weather) == len(dates) and len(readable_forecasts) == 1,
        "no_weather": bool(weather) and not readable_forecasts,
    }
    return {"http_status": True, "response_contract": True,
            **{check: observed[check] for check in case["checks"]}}


def replay_case(client, payload, scenario):
    from .replay import TripReplay

    replay = TripReplay(payload, scenario)
    with patch("app.api.routes.trip.get_trip_planner_agent", side_effect=replay.planner):
        response = client.post("/api/trip/plan", json=payload)
    return response, replay


def run_cases(client, cases, start, repeat, replay_mode):
    runs = []
    for case in cases:
        payload = request_for(case, start)
        samples = []
        for _ in range(repeat):
            started = perf_counter()
            try:
                if replay_mode:
                    with redirect_stdout(io.StringIO()):
                        response, fixture = replay_case(client, payload, case.get("scenario", "happy"))
                else:
                    response, fixture = client.post("/api/trip/plan", json=payload), None
                elapsed = (perf_counter() - started) * 1000
                checks = score(response, case, payload, fixture)
                status = response.status_code
            except (httpx.RequestError, ValueError, TypeError, AttributeError):
                elapsed, status, checks = (perf_counter() - started) * 1000, None, {"response_contract": False}
            samples.append({"ms": round(elapsed, 2), "status": status, "checks": checks,
                            "passed": all(checks.values())})
        runs.append({"id": case["id"], "samples": samples,
                     "passed": all(sample["passed"] for sample in samples)})
    return runs


def percentile95(values):
    return sorted(values)[math.ceil(len(values) * 0.95) - 1] if values else None


def stats(runs):
    timings = [sample["ms"] for row in runs for sample in row["samples"]]
    return {"passed": sum(row["passed"] for row in runs), "total": len(runs),
            "p50_ms": round(median(timings), 2),
            "p95_ms": percentile95(timings)}


def markdown(report, previous=None):
    summary = report["summary"]
    lines = [f"# Binggo Travel 评测 · {report['revision']}", "",
             f"模式 {report['mode']} · 每例 {report['repeat']} 次 · 数据集 {report['dataset'][:12]}",
             "", "| 指标 | 当前 | 基线 |", "| --- | ---: | ---: |"]
    baseline = previous["summary"] if previous else {}
    for text, key in (("通过用例", "passed"), ("用例总数", "total"), ("P50 毫秒", "p50_ms"),
                      ("P95 毫秒", "p95_ms")):
        lines.append(f"| {text} | {summary[key]} | {baseline.get(key, '—')} |")
    old = {case["id"]: case["passed"] for case in previous["results"]} if previous else {}
    lines += ["", "| 用例 | 当前 | 基线 | 未通过检查 |", "| --- | --- | --- | --- |"]
    for case in report["results"]:
        failures = sorted({key for sample in case["samples"] for key, passed in sample["checks"].items()
                           if not passed})
        baseline_result = ("通过" if old[case["id"]] else "失败") if case["id"] in old else "—"
        lines.append(f"| {case['id']} | {'通过' if case['passed'] else '失败'} | "
                     f"{baseline_result} | {', '.join(failures) or '—'} |")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", help="Use a running HTTP API instead of offline replay")
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--start-date", type=date.fromisoformat)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--markdown", type=Path)
    parser.add_argument("--compare", type=Path, help="Earlier JSON report with the same settings")
    parser.add_argument("--strict", action="store_true", help="Exit nonzero if a case fails")
    args = parser.parse_args()
    if args.repeat < 1:
        parser.error("--repeat must be positive")
    replay_mode = not args.base_url
    start = args.start_date or (date(2026, 12, 14) if replay_mode else date.today() + timedelta(days=1))
    data = DATASET.read_text(encoding="utf-8").encode("utf-8")
    cases = [case for case in json.loads(data)
             if replay_mode or case.get("scenario") not in FAULT_CASES]
    settings = {"mode": "offline-replay" if replay_mode else "live-http",
                "dataset": hashlib.sha256(data).hexdigest(), "repeat": args.repeat,
                "start_date": start.isoformat(), "cases": [case["id"] for case in cases]}
    previous = json.loads(args.compare.read_text(encoding="utf-8")) if args.compare else None
    if previous and any(previous.get(key) != value for key, value in settings.items()):
        parser.error("the comparison report must use the same dataset, mode, dates and repetitions")
    if replay_mode:
        from fastapi.testclient import TestClient
        from app.api.main import app

        client = TestClient(app, raise_server_exceptions=False)
    else:
        client = httpx.Client(base_url=args.base_url, timeout=90)
    with closing(client) as session:
        results = run_cases(session, cases, start, args.repeat, replay_mode)
    revision = subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True).stdout.strip()
    report = {**settings, "revision": revision or "unknown", "summary": stats(results), "results": results}
    text = markdown(report, previous)
    print(text, end="")
    for path, contents in ((args.output, json.dumps(report, ensure_ascii=False, indent=2) + "\n"),
                           (args.markdown, text)):
        if path:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(contents, encoding="utf-8")
    return int(args.strict and any(not row["passed"] for row in results))


if __name__ == "__main__":
    raise SystemExit(main())
