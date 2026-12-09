"""LangGraph orchestration with parallel lookups and bounded plan repair."""

from collections import Counter
from datetime import date, timedelta
from functools import lru_cache
from typing import TypedDict

from langgraph.graph import END, START, StateGraph
from pydantic import BaseModel, Field, ValidationError

from ..models.schemas import Attraction, Budget, DayPlan, Hotel, Meal, TripPlan, TripRequest, WeatherInfo
from ..services.llm_service import TravelModel, TravelModelError
from ..services.trip_tools import AmapTripTools
from .trip_roles import attraction_search, hotel_search, model_json, weather_lookup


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
    draft: list[PlannedDay]
    accepted: dict[str, PlannedDay]
    problems: dict[str, str]
    plan: TripPlan


def review_draft(draft, dates, attractions, hotels, reserved=()):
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
        elif len(picks) != len(row.poi_ids) or picks.intersection(used):
            errors[day] = "景点重复"
        elif not picks and set(attractions).difference(used):
            errors[day] = "候选可用但当天未安排景点"
        else:
            valid[day] = row
            used.update(picks)
    return valid, errors


class LangGraphTripPlanner:
    def __init__(self, tools, model):
        self.tools = tools
        self.model = model
        graph = StateGraph(TripState)
        graph.add_node("search_attractions", self._attractions)
        graph.add_node("lookup_weather", self._weather)
        graph.add_node("search_hotels", self._hotels)
        graph.add_node("plan", self._plan)
        graph.add_node("review", self._review)
        graph.add_node("repair", self._repair)
        graph.add_node("finish", self._finish)
        lookups = ["search_attractions", "lookup_weather", "search_hotels"]
        for node in lookups:
            graph.add_edge(START, node)
        graph.add_edge(lookups, "plan")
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
        )
        return {"accepted": accepted, "problems": problems}

    @staticmethod
    def _next(state):
        return "repair" if state["problems"] else "finish"

    async def _repair(self, state):
        dates = list(state["problems"])
        reserved = {poi_id for row in state["accepted"].values() for poi_id in row.poi_ids}
        draft = await self._draft("repair", state, dates, reserved, state["problems"])
        accepted, problems = review_draft(draft, dates, state["attractions"], state["hotels"], reserved)
        return {"accepted": {**state["accepted"], **accepted}, "problems": problems}

    @staticmethod
    def _finish(state):
        request = state["request"]
        days = []
        used = {poi_id for row in state["accepted"].values() for poi_id in row.poi_ids}
        fallback_hotel = next(iter(state["hotels"].values()), None)
        for index, day in enumerate(state["dates"]):
            row = state["accepted"].get(day)
            if row is None:
                ids = [poi_id for poi_id in state["attractions"] if poi_id not in used][:2]
                used.update(ids)
                row = PlannedDay(date=day, poi_ids=ids)
            places = [state["attractions"][poi_id] for poi_id in row.poi_ids]
            days.append(DayPlan(
                date=day, day_index=index, transportation=request.transportation,
                accommodation=request.accommodation, attractions=places,
                hotel=state["hotels"].get(row.hotel_id) or fallback_hotel,
                description="、".join(place.name for place in places) or "当天景点待确认",
                meals=[Meal(type=kind, name=name) for kind, name in (
                    ("breakfast", "早餐"), ("lunch", "午餐"), ("dinner", "晚餐"),
                )],
            ))
        known_tickets = sum(place.ticket_price for row in days for place in row.attractions)
        known_hotels = sum(row.hotel.estimated_cost for row in days if row.hotel)
        daily_transport = {"步行": 20, "公共交通": 40, "自驾": 180, "混合": 80}
        transport = daily_transport.get(request.transportation, 60) * len(days)
        notices = [state[key] for key in ("attraction_notice", "weather_notice", "hotel_notice") if state[key]]
        if state["problems"]:
            notices.append("部分日期已按可核验的候选地点补排")
        return {"plan": TripPlan(
            city=request.city, start_date=request.start_date, end_date=request.end_date,
            days=days, weather_info=state["weather"], warnings=notices,
            overall_suggestions="预算汇总已知费用和交通估算，门票、住宿和餐饮请以实际价格为准。",
            budget=Budget(total_attractions=known_tickets, total_hotels=known_hotels,
                          total_transportation=transport, total=known_tickets + known_hotels + transport),
        )}


@lru_cache(maxsize=1)
def get_trip_planner_agent():
    return LangGraphTripPlanner(AmapTripTools(), TravelModel())
