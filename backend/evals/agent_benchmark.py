"""Evaluate tool calls, graph dependencies, and venue failures through the trip API."""

import argparse
import asyncio
from datetime import date, timedelta
import hashlib
import json
import os
from pathlib import Path
import subprocess
from types import SimpleNamespace
from unittest.mock import patch

from httpx import ASGITransport, AsyncClient

from app.agents.trip_planner_agent import LangGraphTripPlanner
from app.api.main import app
from app.config import get_settings
from app.rag.embeddings import LocalEmbeddings
from app.rag.models import KnowledgeSource
from app.rag.service import VenueRag
from app.rag.store import KnowledgeStore
from app.services.trip_tools import AmapTripTools
from app.trip_trace import capture_trace, span

from .rag_runner import endpoint

CITY = "轨迹评测城"
CLOSED_ID = "bench-venue-closure"
CHECKS = (
    ("tool-poi-grounding", "normal", False),
    ("parallel-dependencies", "delayed", False),
    ("invalid-input-no-side-effects", "invalid", False),
    ("retrieval-top5-with-distractors", "closed", True),
    ("dated-notice-takes-precedence", "closed", True),
    ("repair-does-not-touch-next-day", "closed", True),
    ("weather-timeout-keeps-itinerary", "weather-timeout", False),
    ("conflicting-evidence-is-uncertain", "conflict", True),
)


def corpus():
    def record(identity, venue, effect, body, start="2026-12-10", until="2026-12-28", priority=0):
        return (KnowledgeSource(
            id=f"bench-venue-{identity}", city=CITY, venue_id=f"bench-{venue}",
            venue_name="东馆" if venue == "east" else "西馆",
            title=f"{venue} {identity}", url=f"https://example.org/venue-benchmark/{identity}",
            reviewed_on="2026-12-09", valid_from=start, valid_until=until,
            priority=priority, file=f"{identity}.md", rules=[{"effect": effect, "note": body}],
        ), body)

    records = [
        record("regular", "east", "open", "东馆常规开放，入场请查有效公告。"),
        record("closure", "east", "closed", "东馆临时闭馆公告，12月15日当天暂停开放，无法参观。",
               "2026-12-15", "2026-12-15", 100),
        record("stale", "east", "closed", "东馆临时闭馆公告，旧日期停止参观。",
               "2026-11-09", "2026-11-12", 100),
        record("wrong-hall", "west", "closed", "同名博物馆西馆临时闭馆公告，12月15日停止参观。",
               "2026-12-15", "2026-12-15", 100),
        record("conflict-a", "east", "closed", "东馆临时闭馆公告，12月17日停止入场。",
               "2026-12-17", "2026-12-17", 100),
        record("conflict-b", "east", "open", "东馆12月17日对外开放，照常入场。",
               "2026-12-17", "2026-12-17", 100),
    ]
    for index, fact in enumerate(("商店纪念品", "寄存柜尺寸", "语音导览语言", "咖啡饮品", "馆内摄影", "展板介绍")):
        records.append(record(f"noise-{index}", "east", "advisory", f"东馆参观服务：{fact}。"))
    return records


class MapFixture:
    places = {"poi-east": "东馆", "poi-next": "次日馆", "poi-backup": "替代馆"}
    coordinates = {"poi-east": "121.50,31.20", "poi-next": "121.51,31.21", "poi-backup": "121.52,31.22"}

    def __init__(self, scenario):
        self.scenario = scenario

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_):
        return None

    async def call_tool(self, name, args):
        if self.scenario == "delayed":
            await asyncio.sleep(0.025)
        if name == "maps_text_search":
            rows = [{"id": "hotel-1", "name": "评测酒店"}] if "酒店" in args["keywords"] else [
                {"id": poi_id, "name": label} for poi_id, label in self.places.items()
            ]
            data = {"pois": rows}
        elif name == "maps_search_detail":
            poi_id = args["id"]
            data = {"id": poi_id, "location": self.coordinates[poi_id], "name": self.places[poi_id]}
        elif name == "maps_weather":
            if self.scenario == "weather-timeout":
                raise TimeoutError("injected weather timeout")
            data = {"forecasts": [{"date": "2026-12-15", "dayweather": "晴", "daytemp": "12"}]}
        else:
            raise AssertionError(f"unexpected tool {name}")
        return SimpleNamespace(data=data)


class BenchmarkModel:
    async def complete(self, task, context):
        with span("model", task, {"simulated": True}):
            picks = {
                "2026-12-15": "poi-east",
                "2026-12-16": "poi-next",
                "2026-12-17": "poi-east",
                "2026-12-18": "poi-next",
            }
            return json.dumps({"days": [
                {"date": day, "poi_ids": ["poi-backup" if task == "repair" else picks[day]]}
                for day in context["dates"]
            ]})


def payload(scenario):
    start = date(2026, 12, 17) if scenario == "conflict" else date(2026, 12, 15)
    end = start + timedelta(days=-1 if scenario == "invalid" else 1)
    return {"city": CITY, "start_date": start.isoformat(), "end_date": end.isoformat(),
            "travel_days": 2, "transportation": "公共交通", "accommodation": "酒店",
            "preferences": ["博物馆"], "free_text_input": "核对东馆临时闭馆公告及访问日期"}


def assertions(case_id, status, plan, trace):
    tools = [event for event in trace.events if event.kind == "tool"]
    nodes = {event.name: event for event in trace.events if event.kind == "node"}
    if case_id == "invalid-input-no-side-effects":
        return {"http_422": status == 422, "no_execution": not trace.events}
    if status != 200 or not plan.get("days"):
        return {"valid_trip_response": False}
    checks = {"valid_trip_response": True}
    days = [row["attractions"] for row in plan["days"]]
    notes = plan["venue_notices"]
    if case_id == "tool-poi-grounding":
        searches = [event.attributes for event in tools if event.name == "maps_text_search"]
        ids = {event.attributes.get("id") for event in tools if event.name == "maps_search_detail"}
        checks.update(
            search_arguments={"city": CITY, "keywords": "博物馆", "citylimit": "true"} in searches,
            expected_detail_calls=ids == set(MapFixture.coordinates),
            shown_coordinates=bool(days[0]) and days[0][0]["poi_id"] == "poi-east"
                              and days[0][0]["location"] == {"longitude": 121.5, "latitude": 31.2},
        )
    elif case_id == "parallel-dependencies":
        required = ("search_attractions", "lookup_weather", "search_hotels")
        if not set((*required, "retrieve_venue_rules", "plan")) <= nodes.keys():
            return {**checks, "all_required_nodes_observed": False}
        started = [nodes[name].start_ms for name in required]
        ended = [nodes[name].end_ms for name in required]
        checks.update(
            parallel_overlap=max(started) < min(ended),
            rag_follows_poi=nodes["retrieve_venue_rules"].start_ms >= nodes["search_attractions"].end_ms,
            plan_waits_for_inputs=nodes["plan"].start_ms >= max(*ended, nodes["retrieve_venue_rules"].end_ms),
        )
    elif case_id == "retrieval-top5-with-distractors":
        retrieval = next((event for event in trace.events if event.kind == "retrieval"), None)
        sources = retrieval.attributes.get("source_ids", {}).get("poi-east", []) if retrieval else []
        checks.update(
            top5_has_gold=CLOSED_ID in sources[:5],
            ranked_among_other_matches=len(sources) == 5,
            excludes_wrong_hall_and_expired=not {"bench-venue-stale", "bench-venue-wrong-hall"} & set(sources),
        )
    elif case_id == "dated-notice-takes-precedence":
        checks.update(
            substitute_on_closed_day=[place["poi_id"] for place in days[0]] == ["poi-backup"],
            closure_cites_current_notice=any(row["kind"] == "closed" and row["source_ids"] == [CLOSED_ID] for row in notes),
        )
    elif case_id == "repair-does-not-touch-next-day":
        repairs = [e for e in trace.events if e.kind == "node" and e.name == "repair"]
        checks.update(
            only_first_date_repaired=[e.attributes["dates"] for e in repairs] == [["2026-12-15"]],
            next_day_still_same=[place["poi_id"] for place in days[1]] == ["poi-next"],
            substitute_on_closed_day=[place["poi_id"] for place in days[0]] == ["poi-backup"],
        )
    elif case_id == "weather-timeout-keeps-itinerary":
        weather = [event for event in tools if event.name == "maps_weather"]
        checks.update(
            exactly_two_timed_out_calls=[event.status for event in weather] == ["TimeoutError", "TimeoutError"],
            forecasts_marked_unknown=all(row["day_temp"] is None for row in plan["weather_info"]),
            trip_preserved=all(days) and all(row["hotel"] for row in plan["days"]),
        )
    else:
        checks.update(
            conflicting_rules_cited=any(row["kind"] == "uncertain" and set(row["source_ids"]) ==
                                       {"bench-venue-conflict-a", "bench-venue-conflict-b"} for row in notes),
            no_unsupported_status=not any(row["date"] == "2026-12-17" and row["poi_id"] == "poi-east"
                                          and row["kind"] in {"open", "closed"} for row in notes),
        )
    return checks


async def run(cases, rag):
    results = []
    async with AsyncClient(transport=ASGITransport(app=app, raise_app_exceptions=False),
                           base_url="http://benchmark.local") as client:
        for identity, scenario, needs_rag in cases:
            tools = AmapTripTools()
            tools.client = lambda: MapFixture(scenario)
            planner = LangGraphTripPlanner(tools, BenchmarkModel(), rag if needs_rag else None)
            with patch("app.api.routes.trip.get_trip_planner_agent", return_value=planner), \
                    patch.object(get_settings(), "trip_timing_enabled", False), capture_trace() as trace:
                response = await client.post("/api/trip/plan", json=payload(scenario))
            plan = response.json().get("data", {}) if response.status_code == 200 else {}
            checks = assertions(identity, response.status_code, plan, trace)
            results.append({"id": identity, "passed": all(checks.values()), "checks": checks,
                            "trace": trace.rows()})
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tools-only", action="store_true", help="Run the four cases that do not use pgvector")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--markdown", type=Path)
    args = parser.parse_args()
    cases = [case for case in CHECKS if not args.tools_only or not case[2]]
    rag = None
    if not args.tools_only:
        dsn = os.getenv("RAG_EVAL_DATABASE_URL")
        settings = get_settings()
        if not dsn or (settings.rag_database_url and endpoint(dsn) == endpoint(settings.rag_database_url)):
            parser.error("configure RAG_EVAL_DATABASE_URL for a dedicated evaluation database")
        store = KnowledgeStore(dsn, LocalEmbeddings(settings.rag_cache_dir))
        store.init()
        store.import_sources(corpus())
        rag = VenueRag(store)
    results = asyncio.run(run(cases, rag))
    revision = subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True).stdout.strip()
    digest = hashlib.sha256(Path(__file__).read_text(encoding="utf-8").encode()).hexdigest()
    passed = sum(row["passed"] for row in results)
    lines = ["# Agent 执行轨迹评测", "", f"通过 {passed}/{len(results)} · 提交 {revision} · 基准 {digest[:12]}",
             "", "| 用例 | 结果 | 失败检查 |", "| --- | --- | --- |"]
    for row in results:
        failed = ", ".join(check for check, ok in row["checks"].items() if not ok)
        lines.append(f"| {row['id']} | {'通过' if row['passed'] else '失败'} | {failed or '—'} |")
    report = "\n".join(lines) + "\n"
    print(report, end="")
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps({"revision": revision, "benchmark": digest, "results": results},
                                          ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.markdown:
        args.markdown.parent.mkdir(parents=True, exist_ok=True)
        args.markdown.write_text(report, encoding="utf-8")
    return int(passed != len(results))


if __name__ == "__main__":
    raise SystemExit(main())
