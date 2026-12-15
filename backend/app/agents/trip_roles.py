"""Travel roles with explicit tool and model budgets."""

import json
from itertools import islice
from typing import Literal

from pydantic import BaseModel, Field, ValidationError

from ..models.schemas import WeatherInfo
from ..services.llm_service import TravelModelError
from ..services.trip_tools import TravelToolError


class SearchAction(BaseModel):
    action: Literal["search", "stop"]
    keyword: str = Field(default="", max_length=40)


def model_json(raw):
    text = raw.strip()
    if text.startswith("\x60\x60\x60") and text.endswith("\x60\x60\x60"):
        _, separator, body = text.partition("\n")
        if separator:
            text = body[:-3].strip()
    return json.loads(text)


async def attraction_search(tools, model, request):
    """Search, observe the candidate count, and give the model one additional action."""
    themes = {"历史文化": "名胜古迹", "自然风光": "风景名胜", "艺术": "美术馆",
              "美食": "美食街", "购物": "步行街", "休闲": "公园"}
    keywords = [themes.get(pref, pref)[:40] for pref in request.preferences]
    keyword = keywords[0] if keywords else "旅游景点"
    candidates = {}
    searched = set()
    for attempt in range(2):
        try:
            searched.add(keyword)
            results = await tools.search_attractions(request.city, keyword)
        except (TravelToolError, TimeoutError):
            return {}, "景点工具暂不可用"
        candidates.update((place.poi_id, place) for place in results if place.poi_id)
        if candidates:
            break
        if attempt == 0:
            try:
                action = SearchAction.model_validate(model_json(await model.complete("search", {
                    "city": request.city, "preferences": request.preferences,
                    "observation": {"keyword": keyword, "candidate_count": 0},
                })))
            except (TravelModelError, ValidationError, ValueError, TimeoutError):
                break
            alternative = action.keyword.strip()
            if action.action != "search" or not alternative or alternative == keyword:
                break
            keyword = alternative
    # Supplement sparse results without discarding verified places on provider failure.
    target = request.travel_days * 2
    extra = [*keywords[1:], "旅游景点", "博物馆", "公园", "名胜古迹", "风景名胜", "美术馆"]
    for term in dict.fromkeys(extra):
        if len(candidates) >= target or len(searched) >= min(8, 2 + request.travel_days):
            break
        if term in searched:
            continue
        searched.add(term)
        try:
            results = await tools.search_attractions(request.city, term)
        except (TravelToolError, TimeoutError):
            break
        candidates.update((place.poi_id, place) for place in results if place.poi_id)
    if not candidates:
        return {}, "没有检索到可核验的景点"
    return dict(islice(candidates.items(), max(12, request.travel_days * 3))), ""


async def hotel_search(tools, request):
    """Filter and rank candidates, widening the query once if results are empty."""
    preferred = request.accommodation[:40].strip() or "酒店"
    try:
        hotels = await tools.search_hotels(request.city, preferred)
        if not hotels and preferred != "酒店":
            hotels = await tools.search_hotels(request.city, "酒店")
    except (TravelToolError, TimeoutError):
        return {}, "酒店工具暂不可用"
    ordered = sorted(hotels.items(), key=lambda item: (
        preferred not in f"{item[1].name} {item[1].type}", item[1].location is None, item[1].name,
    ))
    return dict(ordered[:8]), "" if ordered else "未找到住宿候选"


async def weather_lookup(tools, request, dates):
    """Map forecasts to requested dates and retry provider failure once."""
    forecasts = []
    for _ in range(2):
        try:
            forecasts = await tools.forecasts(request.city)
            break
        except (TravelToolError, TimeoutError):
            continue
    date_set = set(dates)
    by_date = {row.date: row for row in forecasts if row.date in date_set and row.day_weather}
    weather = [by_date.get(day) or WeatherInfo(date=day, day_weather="预报待确认", night_weather="预报待确认")
               for day in dates]
    notice = "" if len(by_date) == len(dates) else "部分或全部日期的天气预报待确认"
    return weather, notice
