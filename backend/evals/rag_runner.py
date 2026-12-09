"""Score retrieval and trip rules on a separate synthetic venue collection."""

import argparse
import asyncio
from datetime import date, timedelta
import hashlib
import json
import os
from pathlib import Path
import statistics
import subprocess
from time import perf_counter

from psycopg.conninfo import conninfo_to_dict

from app.agents.trip_planner_agent import LangGraphTripPlanner
from app.config import get_settings
from app.models.schemas import Attraction, Location, TripRequest
from app.rag.embeddings import LocalEmbeddings
from app.rag.models import KnowledgeSource
from app.rag.service import VenueRag
from app.rag.store import KnowledgeStore
from app.services.llm_service import TravelModel
from app.trip_trace import capture_trace, span

from .runner import percentile95

CITY = "场馆评测城"
DATASET = Path(__file__).with_name("rag_cases.json")


def collection():
    def source(suffix, venue, rules, begin="2026-12-10", end="2026-12-31", priority=0):
        label = "东馆" if venue == "east" else "西馆"
        key = f"rg-eval-{suffix}"
        metadata = KnowledgeSource(
            id=key, city=CITY, venue_id=f"eval-{venue}", venue_name=label,
            aliases=["评测博物馆"], poi_ids=["eval-east-poi"] if venue == "east" else [],
            title=f"{label}参观资料 {suffix}", url=f"https://example.org/rag-evaluation/{key}",
            reviewed_on="2026-12-09", valid_from=begin, valid_until=end, priority=priority,
            file=f"{key}.md", rules=rules,
        )
        body = f"# {metadata.title}\n\n" + "\n\n".join(rule["note"] for rule in rules)
        return metadata, body

    documents = []
    for venue, closed in (("east", 1), ("west", 0)):
        label = "东馆" if venue == "east" else "西馆"
        documents.append(source(f"{venue}-regular", venue, [
            {"effect": "closed", "weekdays": [closed], "note": f"{label}常规闭馆日为周{'一二'[closed]}。"},
            {"effect": "open", "weekdays": [day for day in range(7) if day != closed],
             "note": f"{label}其他日期可参观，开放时间 10:00–17:00。"},
            {"effect": "reservation", "note": f"{label}参观前需要预约。"},
        ]))
    for suffix, effect, value in (
        ("east-closed", "closed", "2026-12-16"), ("east-open", "open", "2026-12-22"),
        ("east-conflict-a", "closed", "2026-12-24"), ("east-conflict-b", "open", "2026-12-24"),
    ):
        action = "闭馆" if effect == "closed" else "开放"
        documents.append(source(suffix, "east", [
            {"effect": effect, "note": f"临时公告：东馆在 {value} {action}。"},
        ], value, value, 100))
    return documents


def poi(poi_id, name):
    return Attraction(poi_id=poi_id, name=name, address="评测地点",
                      location=Location(longitude=121.5, latitude=31.2),
                      visit_duration=60, description="评测场馆")


class CaseTools:
    def __init__(self, target):
        self.places = [target, poi("eval-backup", "可替代场馆"), poi("eval-second-day", "次日场馆")]

    async def search_attractions(self, city, keyword):
        return self.places

    async def search_hotels(self, city, keyword):
        return {}

    async def forecasts(self, city):
        return []


class ReplayModel:
    async def complete(self, task, context):
        # Intentionally select the first candidate. The planner must enforce closure itself.
        days = [{"date": day, "poi_ids": [context["attractions"][i]["id"]]}
                for i, day in enumerate(context["dates"]) if i < len(context["attractions"])]
        with span("model", task, {"simulated": True}):
            return json.dumps({"days": days})


class MeasuredRag:
    def __init__(self, rag):
        self.rag = rag
        self.result = None
        self.elapsed_ms = 0

    async def lookup(self, *args):
        start = perf_counter()
        try:
            self.result = await self.rag.lookup(*args)
            return self.result
        finally:
            self.elapsed_ms = (perf_counter() - start) * 1000


async def assess_case(case, rag, live_model):
    day = case["date"]
    last = (date.fromisoformat(day) + timedelta(days=1)).isoformat()
    target = poi(case.get("poi_id", "eval-target"), case["venue"])
    request = TripRequest(city=case.get("city", CITY), start_date=day, end_date=last, travel_days=2,
                          transportation="公共交通", accommodation="酒店", preferences=["场馆开放预约"],
                          free_text_input=f"第一天优先参观{target.name}。若当天闭馆，请安排替代地点并说明原因。")
    tracked = MeasuredRag(rag) if rag else None
    planner = LangGraphTripPlanner(CaseTools(target), TravelModel() if live_model else ReplayModel(), tracked)
    start = perf_counter()
    with capture_trace() as trace:
        result = await planner.plan_trip(request)
    latency = (perf_counter() - start) * 1000
    model_events = [event for event in trace.events if event.kind == "model"]
    metered = [event for event in model_events if "input_tokens" in event.attributes]
    placed = [place.poi_id for place in result.days[0].attractions]
    target_notes = [note for note in result.venue_notices if note.date == day and note.poi_id == target.poi_id]
    evidence = tracked.result if tracked else None
    retrieved = {hit.source.id for hit in evidence.hits.get(target.poi_id, [])} if evidence else set()
    gold = set(case["sources"])
    cited = {source_id for note in target_notes for source_id in note.source_ids}
    allowance = {"rg-eval-east-regular"} if case["id"] in {
        "special-opening", "equal-priority-conflict",
    } else set()
    registered = {source.id for source in result.sources
                  if source.valid_from <= date.fromisoformat(day) <= source.valid_until}
    if case["status"] == "closed":
        task_checks = {"closed_venue_excluded": target.poi_id not in placed, "usable_substitute": bool(placed),
                       "closure_notice": any(note.kind == "closed" for note in target_notes)}
    elif case["status"] == "open":
        task_checks = {"target_scheduled": target.poi_id in placed}
    else:
        task_checks = {"uncertainty_notice": any(note.kind == "uncertain" for note in target_notes)}
    if case.get("notice"):
        task_checks["required_notice"] = any(note.kind == case["notice"] for note in target_notes)
    actual = evidence.days.get((day, target.poi_id)) if evidence else None
    return {
        "id": case["id"], "passed": all(task_checks.values()), "checks": task_checks, "date": day,
        "expected_status": case["status"], "observed_status": actual.status if actual else "unknown",
        "expected_sources": sorted(gold), "retrieved_sources": sorted(retrieved),
        "cited_sources": sorted(cited), "incorrect_citations": sorted(cited - (gold | allowance) | (cited - registered)),
        "recall_at_5": len(gold & retrieved) / len(gold) if gold else None,
        "gold_cited": bool(gold and gold <= cited), "search_ms": round(tracked.elapsed_ms, 2) if tracked else None,
        "request_ms": round(latency, 2), "second_day": [row.poi_id for row in result.days[1].attractions],
        "model_calls": len(model_events), "metered_calls": len(metered),
        "input_tokens": sum(event.attributes["input_tokens"] for event in metered) if metered else None,
        "output_tokens": sum(event.attributes["output_tokens"] for event in metered) if metered else None,
        "trace": trace.rows(),
        "knowledge_unavailable": bool(result.warnings and "场馆规则知识库暂不可用" in " ".join(result.warnings)),
    }


def report(rows):
    timings = [row["request_ms"] for row in rows]
    recalls = [row["recall_at_5"] for row in rows if row["recall_at_5"] is not None]
    expected = sum(bool(row["expected_sources"]) for row in rows)
    cited = sum(len(row["cited_sources"]) for row in rows)
    correct = cited - sum(len(row["incorrect_citations"]) for row in rows)
    return {"task_pass": sum(row["passed"] for row in rows), "tasks": len(rows),
            "recall_at_5": statistics.mean(recalls) if recalls else None,
            "citation_coverage": sum(row["gold_cited"] for row in rows) / expected if expected else None,
            "citation_precision": correct / cited if cited else None,
            "model_calls": sum(row["model_calls"] for row in rows),
            "metered_calls": sum(row["metered_calls"] for row in rows),
            "input_tokens": token_total(rows, "input_tokens"),
            "output_tokens": token_total(rows, "output_tokens"),
            "p95_ms": percentile95(timings),
            "retrieval_p95_ms": percentile95([row["search_ms"] for row in rows if row["search_ms"] is not None])}


def token_total(rows, key):
    values = [row[key] for row in rows if row[key] is not None]
    return sum(values) if values else None


async def run(rag, cases, live_model):
    revision = subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True).stdout.strip()
    out = {"mode": "live-model" if live_model else "scripted-model",
           "corpus": "synthetic venue fixtures",
           "revision": revision or "unknown",
           "dataset": hashlib.sha256(json.dumps(cases, ensure_ascii=False, sort_keys=True).encode()).hexdigest(),
           "model": (os.getenv("LLM_MODEL_ID") or get_settings().openai_model) if live_model else "replay"}
    providers = {"off": None, "on": rag}
    results = {"off": [], "on": []}
    await asyncio.to_thread(rag.store.embeddings.query, "场馆开放与预约")
    for index, case in enumerate(cases):
        order = ("off", "on") if index % 2 == 0 else ("on", "off")
        for name in order:
            results[name].append(await assess_case(case, providers[name], live_model))
    for name, rows in results.items():
        out[name] = {"summary": report(rows), "results": rows}
    out["closed_day_preservation"] = [
        {"id": old["id"], "preserved": old["second_day"] == new["second_day"]}
        for old, new in zip(out["off"]["results"], out["on"]["results"], strict=True)
        if old["expected_status"] == "closed"
    ]
    return out


def markdown(outcome):
    off, on = (outcome[mode]["summary"] for mode in ("off", "on"))
    lines = ["# 场馆 RAG 对比评测", "", f"模式 `{outcome['mode']}` · 提交 `{outcome['revision']}` · 数据集 `{outcome['dataset'][:12]}`",
             "", "| 指标 | RAG 关闭 | RAG 开启 |", "| --- | ---: | ---: |",
             f"| 任务通过 | {off['task_pass']}/{off['tasks']} | {on['task_pass']}/{on['tasks']} |"]
    for title, key in (("Recall@5", "recall_at_5"), ("引用覆盖率", "citation_coverage"),
                       ("引用正确率", "citation_precision")):
        values = ["—" if row[key] is None else f"{row[key]:.1%}" for row in (off, on)]
        lines.append(f"| {title} | {values[0]} | {values[1]} |")
    lines += [f"| 请求 P95（毫秒） | {off['p95_ms']} | {on['p95_ms']} |",
              f"| 检索 P95（毫秒） | — | {on['retrieval_p95_ms']} |"]
    for title, key in (("模型调用", "model_calls"), ("返回 Token 用量的调用", "metered_calls"),
                       ("输入 Token", "input_tokens"), ("输出 Token", "output_tokens")):
        values = ["—" if row[key] is None else str(row[key]) for row in (off, on)]
        lines.append(f"| {title} | {values[0]} | {values[1]} |")
    lines += ["",
              "| 用例 | 预期状态 | 实际状态 | RAG 关闭 | RAG 开启 | 开启后失败检查 |",
              "| --- | --- | --- | --- | --- | --- |"]
    for left, right in zip(outcome["off"]["results"], outcome["on"]["results"], strict=True):
        failures = ", ".join(key for key, ok in right["checks"].items() if not ok)
        lines.append(f"| {right['id']} | {right['expected_status']} | {right['observed_status']} | "
                     f"{'通过' if left['passed'] else '失败'} | {'通过' if right['passed'] else '失败'} | {failures or '—'} |")
    return "\n".join(lines) + "\n"


def endpoint(dsn):
    parts = conninfo_to_dict(dsn)
    return tuple(parts.get(key, fallback) for key, fallback in
                 (("host", "localhost"), ("port", "5432"), ("dbname", "postgres")))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--markdown", type=Path)
    parser.add_argument("--live-model", action="store_true", help="Use the configured LLM and incur API usage")
    parser.add_argument("--case", action="append", help="Case ID to run. Can be repeated.")
    parser.add_argument("--strict", action="store_true")
    args = parser.parse_args()
    dsn = os.getenv("RAG_EVAL_DATABASE_URL")
    if not dsn:
        parser.error("set RAG_EVAL_DATABASE_URL for a dedicated evaluation database")
    settings = get_settings()
    if settings.rag_database_url and endpoint(dsn) == endpoint(settings.rag_database_url):
        parser.error("evaluation must use a separate database")
    cases = json.loads(DATASET.read_text(encoding="utf-8"))
    if args.case:
        wanted = set(args.case)
        if unknown := wanted - {case["id"] for case in cases}:
            parser.error(f"unknown case IDs: {', '.join(sorted(unknown))}")
        cases = [case for case in cases if case["id"] in wanted]
    store = KnowledgeStore(dsn, LocalEmbeddings(settings.rag_cache_dir))
    store.init()
    store.import_sources(collection())
    outcome = asyncio.run(run(VenueRag(store), cases, args.live_model))
    print(json.dumps({mode: outcome[mode]["summary"] for mode in ("off", "on")}, ensure_ascii=False, indent=2))
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(outcome, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.markdown:
        args.markdown.parent.mkdir(parents=True, exist_ok=True)
        args.markdown.write_text(markdown(outcome), encoding="utf-8")
    return int(args.strict and (
        outcome["on"]["summary"]["task_pass"] != len(cases)
        or any(row["knowledge_unavailable"] or row["incorrect_citations"]
               or row["expected_status"] != row["observed_status"] for row in outcome["on"]["results"])
        or (not args.live_model and any(not row["preserved"] for row in outcome["closed_day_preservation"]))
    ))


if __name__ == "__main__":
    raise SystemExit(main())
