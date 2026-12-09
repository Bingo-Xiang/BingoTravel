"""Synthetic tool replies and model drafts for offline replay."""

import json
from datetime import date, timedelta
from app.agents.trip_planner_agent import LangGraphTripPlanner
from app.models.schemas import Attraction, Hotel, WeatherInfo


class TripReplay:
    def __init__(self, payload, scenario):
        self.scenario = scenario
        self.city = payload["city"]
        start = date.fromisoformat(payload["start_date"])
        self.dates = [(start + timedelta(days=i)).isoformat() for i in range(payload["travel_days"])]
        self.pois = [
            {
                "poi_id": f"fixture-poi-{i + 1}",
                "name": f"{self.city}评测博物馆{i + 1}",
                "address": f"评测地址{i + 1}",
                "location": {"longitude": 120.0 + i * 0.01, "latitude": 30.0},
                "visit_duration": 90,
                "description": "评测样例",
                "category": "博物馆",
                "ticket_price": 20,
            }
            for i in range(len(self.dates) * 2)
        ]
        self.hotel = {
            "poi_id": "fixture-hotel-1",
            "name": f"{self.city}评测酒店",
            "address": "评测地址",
            "type": "经济型酒店",
            "estimated_cost": 0,
        }

    def attractions(self):
        return [] if self.scenario == "poi_empty" else self.pois

    def hotels(self):
        return [] if self.scenario == "hotel_empty" else [self.hotel]

    async def forecasts(self, city):
        if self.scenario == "weather_timeout":
            raise TimeoutError("fixture weather timeout")
        dates = self.dates[:1] if self.scenario == "weather_partial" else self.dates
        return [
            WeatherInfo(date=day, day_weather="晴", night_weather="晴", day_temp=25, night_temp=18)
            for day in dates
        ]

    def draft(self, target_dates, *, revision=False):
        scenario = "happy" if revision else self.scenario
        if scenario == "invalid_draft":
            return "无效的模型响应"
        days = []
        attractions = self.attractions()
        for index, day in enumerate(self.dates):
            if day not in target_dates:
                continue
            places = attractions[index * 2:index * 2 + 2]
            if scenario == "unknown_poi" and index == 0 and places:
                places = [{**places[0], "poi_id": "unknown", "name": "模型虚构地点"}, *places[1:]]
            if scenario == "duplicate_poi" and index == 1 and places:
                places = [attractions[0], *places[1:]]
            days.append({"date": day, "poi_ids": [place["poi_id"] for place in places],
                         "hotel_id": self.hotel["poi_id"] if self.hotels() else None})
        return json.dumps({"days": days}, ensure_ascii=False)

    def planner(self):
        return LangGraphTripPlanner(self, self)

    async def search_attractions(self, city, keyword):
        return [Attraction.model_validate(place) for place in self.attractions()]

    async def search_hotels(self, city, keyword):
        return {row["poi_id"]: Hotel.model_validate(row) for row in self.hotels()}

    async def complete(self, task, context):
        if task == "search":
            return '{"action":"stop"}'
        return self.draft(context["dates"], revision=task == "repair")
