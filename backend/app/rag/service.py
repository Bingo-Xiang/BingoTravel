"""Resolve the venue, retrieve evidence, and apply dated source rules."""

import asyncio
from dataclasses import dataclass, field
from datetime import date
from functools import lru_cache
from typing import Literal

from ..config import get_settings
from ..models.schemas import VenueCitation, VenueNotice
from ..trip_trace import span
from .embeddings import LocalEmbeddings
from .models import KnowledgeSource, SearchHit, normalized
from .store import KnowledgeStore


@dataclass
class DayEvidence:
    status: Literal["open", "closed", "unknown"] = "unknown"
    notes: list[VenueNotice] = field(default_factory=list)


@dataclass
class TripKnowledge:
    days: dict[tuple[str, str], DayEvidence] = field(default_factory=dict)
    hits: dict[str, list[SearchHit]] = field(default_factory=dict)
    sources: dict[str, VenueCitation] = field(default_factory=dict)
    unavailable: bool = False

    def available(self, day, poi_id) -> bool:
        evidence = self.days.get((day, poi_id))
        return evidence is None or evidence.status != "closed"

    def context(self, dates, excluded):
        return [
            {"date": day, "poi_id": poi_id, "status": value.status,
             "notes": [note.model_dump(mode="json") for note in value.notes]}
            for (day, poi_id), value in self.days.items() if day in dates and poi_id not in excluded
        ]

    def context_snippets(self, excluded):
        return [
            {"poi_id": poi_id, "source_id": hit.source.id, "title": hit.source.title,
             "applicable_from": hit.source.valid_from.isoformat(),
             "applicable_until": hit.source.valid_until.isoformat(), "text": hit.text}
            for poi_id, hits in self.hits.items() if poi_id not in excluded for hit in hits[:3]
        ]


def resolve_venue(place, active):
    explicit = {entry["venue_id"] for entry in active if place.poi_id in entry["poi_ids"]}
    by_name = {entry["venue_id"] for entry in active if normalized(place.name) in entry["names"]}
    match = explicit or by_name
    return next(iter(match)) if len(match) == 1 else None


def collect_day(day, place, sources):
    when = date.fromisoformat(day)
    applicable = [
        (source, rule) for source in sources if source.valid_from <= when <= source.valid_until
        for rule in source.rules if rule.applies(when)
    ]
    opening = [(source, rule) for source, rule in applicable if rule.effect in {"open", "closed"}]
    priority = max((source.priority for source, _ in opening), default=-1)
    winning = [(source, rule) for source, rule in opening if source.priority == priority]
    states = {rule.effect for _, rule in winning}
    status = next(iter(states)) if len(states) == 1 else "unknown"
    result = DayEvidence(status=status)
    if len(states) > 1:
        result.notes.append(VenueNotice(
            date=day, poi_id=place.poi_id, venue_name=place.name, kind="uncertain",
            message="同一日期的有效开放规则存在冲突，请以场馆最新公告为准。",
            source_ids=sorted({source.id for source, _ in winning}),
        ))
    selected = [(source, rule) for source, rule in applicable if rule.effect in {"reservation", "advisory"}]
    if len(states) == 1:
        selected += winning
    for source, rule in selected:
        result.notes.append(VenueNotice(
            date=day, poi_id=place.poi_id, venue_name=place.name, kind=rule.effect,
            message=rule.note, source_ids=[source.id],
        ))
    return result


class VenueRag:
    def __init__(self, store):
        self.store = store

    async def lookup(self, request, dates, attractions):
        with span("retrieval", "venue_rules") as event:
            result = await asyncio.to_thread(self._lookup, request, dates, attractions)
            if event is not None:
                event.attributes["source_ids"] = {
                    poi_id: [hit.source.id for hit in hits] for poi_id, hits in result.hits.items()
                }
            return result

    def _lookup(self, request, dates, attractions):
        result = TripKnowledge()
        if not attractions or not dates:
            return result
        first, last = date.fromisoformat(dates[0]), date.fromisoformat(dates[-1])
        with self.store.connect() as conn, conn.transaction():
            # Both metadata and chunks must come from the same knowledge revision.
            conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
            active = self.store.active_for_city(
                conn, request.city, first, last,
                sorted({normalized(place.name) for place in attractions.values()}), list(attractions),
            )
            venues = {poi_id: resolve_venue(place, active) for poi_id, place in attractions.items()}
            if not any(venues.values()):
                return result
            general = " ".join([*request.preferences, request.free_text_input or "",
                                "参观 开放时间 预约 入场 闭馆 临时公告 无障碍"])[:500]
            vector = self.store.embeddings.query(general)
            hits_by_venue = {
                venue: self.store.search(conn, request.city, venue, first, last, vector, general)
                for venue in sorted(set(venues.values()) - {None})
            }
            records = [(KnowledgeSource.model_validate(entry["metadata"]), entry["revision"]) for entry in active]
        for poi_id, venue in venues.items():
            if not venue:
                continue
            hits = hits_by_venue[venue]
            result.hits[poi_id] = hits
            matching = [(record, rev) for record, rev in records if record.venue_id == venue]
            for record, revision in matching:
                result.sources[record.id] = VenueCitation(
                    id=record.id, venue_id=record.venue_id, venue_name=record.venue_name,
                    title=record.title, url=str(record.url), reviewed_on=record.reviewed_on,
                    revision=revision, valid_from=record.valid_from, valid_until=record.valid_until,
                )
            for day in dates:
                result.days[(day, poi_id)] = collect_day(day, attractions[poi_id],
                                                         [record for record, _ in matching])
        return result


@lru_cache(maxsize=1)
def get_venue_rag():
    settings = get_settings()
    if not settings.rag_enabled or not settings.rag_database_url:
        return None
    return VenueRag(KnowledgeStore(settings.rag_database_url, LocalEmbeddings(settings.rag_cache_dir)))
