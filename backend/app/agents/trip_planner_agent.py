"""LangGraph orchestration with parallel lookups and bounded plan repair."""

import asyncio
from collections import Counter
from datetime import date, timedelta
from functools import lru_cache
import logging
from typing import TypedDict

from langgraph.graph import END, START, StateGraph
from pydantic import BaseModel, Field, ValidationError

from ..models.schemas import Attraction, Budget, DayPlan, Hotel, Meal, TripPlan, TripRequest, VenueNotice, WeatherInfo
from ..rag.service import TripKnowledge, get_venue_rag
from ..services.llm_service import TravelModel, TravelModelError
from ..services.trip_tools import AmapTripTools
from ..trip_trace import traced_node
from .trip_roles import attraction_search, hotel_search, model_json, weather_lookup

logger = logging.getLogger(__name__)


def allocate_places(state):
    """Match one open POI per date before assigning additional stops."""
    knowledge = state["knowledge"]
    preferred = {day: row.poi_ids for day, row in state["accepted"].items()}
    choices = {}
    for day in state["dates"]:
        ordered = dict.fromkeys([*preferred.get(day, []), *state["attractions"]])
        choices[day] = [key for key in ordered if not knowledge or knowledge.available(day, key)]
    owners = {}

    def assign(day, seen):
        for key in choices[day]:
            if key not in owners:
                owners[key] = day
                return True
        for key in choices[day]:
            if key in seen:
                continue
            seen.add(key)
            if assign(owners[key], seen):
                owners[key] = day
                return True
        return False

    for day in sorted(choices, key=lambda d: (not preferred.get(d), len(choices[d]))):
        assign(day, set())
    result = {day: [] for day in choices}
    for key, day in owners.items():
        result[day].append(key)
    for day, picks in preferred.items():
        for key in picks:
            if key not in owners:
                result[day].append(key)
                owners[key] = day
    for day, picks in result.items():
        if len(picks) == 1 and not preferred.get(day):
            extra = next((key for key in choices[day] if key not in owners), None)
            if extra:
                picks.append(extra)
                owners[extra] = day
    return result


def daily_meals(city, index, places):
    menus = (
        (("豆浆、烧饼", "炸酱面配小菜", "北京烤鸭"), ("豆腐脑、油饼", "铜锅涮肉", "京味家常菜"),
         ("小米粥、包子", "北京打卤面", "老北京炙子烤肉"))
        if city.removesuffix("市") == "北京" else
        (("豆浆、包子", "当地特色面食", "地方特色菜"), ("粥和蒸点", "家常套餐", "当地小吃拼盘"))
    )
    areas = [places[0].name, places[0].name, places[-1].name] if places else [city] * 3
    return [Meal(type=kind, name=dish, description=f"{time} · 建议在{area}附近用餐", estimated_cost=cost)
            for (kind, time, cost), dish, area in zip(
                [("breakfast", "08:00", 20), ("lunch", "12:00", 50), ("dinner", "18:00", 90)],
                menus[index % len(menus)], areas)]


class PlannedDay(BaseModel):
    date: str
    poi_ids: list[str] = Field(default_factory=list, max_length=3)
    hotel_id: str | None = None


class Draft(BaseModel):
    days: list[PlannedDay] = Field(max_length=30)


class TripState(TypedDict, total=False):
    request: TripRequest
    dates: list[str]
    attractions: dict[str, Attraction]
    hotels: dict[str, Hotel]
    weather: list[WeatherInfo]
    attraction_notice: str
    hotel_notice: str
    weather_notice: str
    knowledge: TripKnowledge | None
    draft: list[PlannedDay]
    accepted: dict[str, PlannedDay]
    problems: dict[str, str]
    plan: TripPlan


def review_draft(draft, dates, attractions, hotels, reserved=(), knowledge=None):
    counts = Counter(day.date for day in draft)
    by_date = {day.date: day for day in draft}
    used = set(reserved)
    valid, errors = {}, {}
    for day in dates:
        row = by_date.get(day)
        if row is None or counts[day] != 1:
            errors[day] = "缺少当天安排或日期重复"
            continue
        picks = set(row.poi_ids)
        if picks.difference(attractions) or (row.hotel_id is not None and row.hotel_id not in hotels):
            errors[day] = "使用了不在候选集中的地点"
        elif knowledge and any(not knowledge.available(day, poi_id) for poi_id in picks):
            errors[day] = "有候选场馆在该日闭馆，应使用其他可安排的景点"
        elif len(picks) != len(row.poi_ids) or picks.intersection(used):
            errors[day] = "景点重复"
        elif not picks and any(poi_id not in used and (knowledge is None or knowledge.available(day, poi_id))
                               for poi_id in attractions):
            errors[day] = "候选可用但当天未安排景点"
        else:
            valid[day] = row
            used.update(picks)
    return valid, errors


class LangGraphTripPlanner:
    def __init__(self, tools, model, rag=None):
        self.tools = tools
        self.model = model
        self.rag = rag
        graph = StateGraph(TripState)
        nodes = {
            "search_attractions": self._attractions, "lookup_weather": self._weather,
            "search_hotels": self._hotels, "retrieve_venue_rules": self._retrieve_venue_rules,
            "plan": self._plan, "review": self._review, "finish": self._finish,
        }
        for name, node in nodes.items():
            graph.add_node(name, traced_node(name, node))
        graph.add_node("repair", traced_node("repair", self._repair,
                                            lambda state: {"dates": list(state["problems"])}))
        lookups = ["search_attractions", "lookup_weather", "search_hotels"]
        for node in lookups:
            graph.add_edge(START, node)
        graph.add_edge("search_attractions", "retrieve_venue_rules")
        graph.add_edge(["retrieve_venue_rules", "lookup_weather", "search_hotels"], "plan")
        graph.add_edge("plan", "review")
        graph.add_conditional_edges("review", self._next, {"repair": "repair", "finish": "finish"})
        graph.add_edge("repair", "finish")
        graph.add_edge("finish", END)
        self.graph = graph.compile()

    async def plan_trip(self, request):
        start = date.fromisoformat(request.start_date)
        dates = [(start + timedelta(days=offset)).isoformat() for offset in range(request.travel_days)]
        return (await self.graph.ainvoke({"request": request, "dates": dates}))["plan"]

    async def _attractions(self, state):
        candidates, notice = await attraction_search(self.tools, self.model, state["request"])
        return {"attractions": candidates, "attraction_notice": notice}

    async def _weather(self, state):
        forecasts, notice = await weather_lookup(self.tools, state["request"], state["dates"])
        return {"weather": forecasts, "weather_notice": notice}

    async def _hotels(self, state):
        hotels, notice = await hotel_search(self.tools, state["request"])
        return {"hotels": hotels, "hotel_notice": notice}

    async def _retrieve_venue_rules(self, state):
        if self.rag is None:
            return {"knowledge": None}
        try:
            knowledge = await asyncio.wait_for(
                self.rag.lookup(state["request"], state["dates"], state["attractions"]), timeout=12,
            )
        except Exception as error:
            logger.warning("Venue knowledge unavailable (%s)", type(error).__name__)
            knowledge = TripKnowledge(unavailable=True)
        return {"knowledge": knowledge}

    async def _draft(self, task, state, dates, reserved=(), feedback=None):
        if not state["attractions"] and not state["hotels"]:
            return [PlannedDay(date=day) for day in dates]
        request = state["request"]
        context = {
            "city": request.city, "dates": dates, "preferences": request.preferences,
            "transportation": request.transportation, "accommodation": request.accommodation,
            "requirements": request.free_text_input or "",
            "attractions": [
                {"id": poi_id, "name": poi.name, "category": poi.category,
                 "position": poi.location.model_dump()}
                for poi_id, poi in state["attractions"].items() if poi_id not in reserved
            ],
            "hotels": [{"id": poi_id, "name": hotel.name, "address": hotel.address}
                       for poi_id, hotel in state["hotels"].items()],
            "weather": [weather.model_dump() for weather in state["weather"] if weather.date in dates],
            "feedback": feedback or {},
        }
        if knowledge := state["knowledge"]:
            context["venue_rules"] = knowledge.context(dates, reserved)
            context["venue_evidence"] = knowledge.context_snippets(reserved)
        try:
            return Draft.model_validate(model_json(await self.model.complete(task, context))).days
        except (TravelModelError, ValidationError, ValueError, TimeoutError):
            return []

    async def _plan(self, state):
        return {"draft": await self._draft("plan", state, state["dates"])}

    @staticmethod
    def _review(state):
        accepted, problems = review_draft(
            state["draft"], state["dates"], state["attractions"], state["hotels"],
            knowledge=state["knowledge"],
        )
        return {"accepted": accepted, "problems": problems}

    @staticmethod
    def _next(state):
        return "repair" if state["problems"] else "finish"

    async def _repair(self, state):
        dates = list(state["problems"])
        reserved = {poi_id for row in state["accepted"].values() for poi_id in row.poi_ids}
        draft = await self._draft("repair", state, dates, reserved, state["problems"])
        accepted, problems = review_draft(
            draft, dates, state["attractions"], state["hotels"], reserved, state["knowledge"],
        )
        return {"accepted": {**state["accepted"], **accepted}, "problems": problems}

    @staticmethod
    def _finish(state):
        request = state["request"]
        knowledge = state["knowledge"]
        days = []
        allocations = allocate_places(state)
        nightly = {"经济型酒店": 250, "舒适型酒店": 450, "豪华酒店": 900, "民宿": 300}.get(request.accommodation, 350)
        fallback_hotel = next(iter(state["hotels"].values()), None)
        for index, day in enumerate(state["dates"]):
            row = state["accepted"].get(day) or PlannedDay(date=day)
            places = [state["attractions"][key] for key in allocations[day]]
            hotel = state["hotels"].get(row.hotel_id) or fallback_hotel
            if index == len(state["dates"]) - 1:
                hotel = None
            elif hotel and not hotel.estimated_cost:
                hotel = hotel.model_copy(update={"estimated_cost": nightly})
            days.append(DayPlan(
                date=day, day_index=index, transportation=request.transportation,
                accommodation=request.accommodation, attractions=places,
                hotel=hotel, lodging_cost=(hotel.estimated_cost if hotel else nightly)
                if index < len(state["dates"]) - 1 else 0,
                description="、".join(place.name for place in places) or "当天景点待确认",
                meals=daily_meals(request.city, index, places),
            ))
        known_tickets = sum(place.ticket_price for row in days for place in row.attractions)
        known_hotels = sum(row.lodging_cost for row in days)
        meals = sum(meal.estimated_cost for row in days for meal in row.meals)
        daily_transport = {"步行": 20, "公共交通": 40, "自驾": 180, "混合": 80}
        transport = daily_transport.get(request.transportation, 60) * len(days)
        notices = [state[key] for key in ("attraction_notice", "weather_notice", "hotel_notice") if state[key]]
        missing = [row.date for row in days if not row.attractions]
        if missing:
            notices.append("可核验且开放的景点不足，以下日期需补充：" + "、".join(missing))
        if state["problems"]:
            notices.append("部分日期已按可核验的候选地点补排")
        venue_notices = []
        citations = []
        if knowledge is not None:
            if knowledge.unavailable:
                notices.append("场馆规则知识库暂不可用，开放与预约情况待确认")
            planned = {(row.date, poi_id) for row in days for poi_id in (place.poi_id for place in row.attractions)}
            closed = {(row.date, poi_id) for row in state["draft"] for poi_id in row.poi_ids
                      if not knowledge.available(row.date, poi_id)}
            for day, poi_id in sorted(planned | closed):
                evidence = knowledge.days.get((day, poi_id))
                if evidence:
                    venue_notices.extend(note for note in evidence.notes
                                         if (day, poi_id) in planned or note.kind == "closed")
                if (day, poi_id) in planned and (not evidence or evidence.status == "unknown"):
                    if not evidence or not any(note.kind == "uncertain" for note in evidence.notes):
                        venue_notices.append(VenueNotice(
                            date=day, poi_id=poi_id, venue_name=state["attractions"][poi_id].name, kind="uncertain",
                            message="当前资料无法确认该日开放情况，请查看场馆最新公告。",
                        ))
            used_sources = {source_id for note in venue_notices for source_id in note.source_ids}
            citations = [knowledge.sources[source_id] for source_id in sorted(used_sources)]
        return {"plan": TripPlan(
            city=request.city, start_date=request.start_date, end_date=request.end_date,
            days=days, weather_info=state["weather"], warnings=notices,
            venue_notices=venue_notices, sources=citations,
            overall_suggestions="按单人、单间估算，住宿按实际过夜天数计算。未报价门票暂按每处50元预留，餐饮和住宿为参考预算。",
            budget=Budget(total_attractions=known_tickets, total_hotels=known_hotels,
                          total_meals=meals, total_transportation=transport,
                          total=known_tickets + known_hotels + meals + transport),
        )}


@lru_cache(maxsize=1)
def get_trip_planner_agent():
    return LangGraphTripPlanner(AmapTripTools(), TravelModel(), get_venue_rag())
