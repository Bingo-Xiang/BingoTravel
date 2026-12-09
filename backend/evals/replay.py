"""Synthetic tool replies and model drafts for offline replay."""

import json
from datetime import date, timedelta
from types import SimpleNamespace

from app.agents.trip_planner_agent import MultiAgentTripPlanner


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

    def forecasts(self):
        if self.scenario == "weather_timeout":
            raise TimeoutError("fixture weather timeout")
        dates = self.dates[:1] if self.scenario == "weather_partial" else self.dates
        return [
            {"date": day, "day_weather": "晴", "night_weather": "晴",
             "day_temp": 25, "night_temp": 18, "wind_direction": "", "wind_power": ""}
            for day in dates
        ]

    def draft(self, *, ids_only=False, revision=False):
        scenario = "happy" if revision else self.scenario
        if scenario == "invalid_draft":
            return "无效的模型响应"
        days = []
        attractions = self.attractions()
        for index, day in enumerate(self.dates):
            places = attractions[index * 2:index * 2 + 2]
            if scenario == "unknown_poi" and index == 0 and places:
                places = [{**places[0], "poi_id": "unknown", "name": "模型虚构地点"}, *places[1:]]
            if scenario == "duplicate_poi" and index == 1 and places:
                places = [attractions[0], *places[1:]]
            row = {"date": day, "description": "评测行程"}
            if ids_only:
                row.update(poi_ids=[place["poi_id"] for place in places],
                           hotel_id=self.hotel["poi_id"] if self.hotels() else None)
            else:
                row.update(attractions=places, hotel=self.hotel if self.hotels() else None)
            days.append(row)
        value = {"days": days}
        if not ids_only:
            try:
                value["weather_info"] = self.forecasts()
            except TimeoutError:
                value["weather_info"] = []
        return json.dumps(value, ensure_ascii=False)

    def planner(self):
        legacy = MultiAgentTripPlanner.__new__(MultiAgentTripPlanner)
        legacy.attraction_agent = SimpleNamespace(run=lambda _: json.dumps(self.attractions()))
        legacy.weather_agent = SimpleNamespace(run=lambda _: json.dumps(self.forecasts()))
        legacy.hotel_agent = SimpleNamespace(run=lambda _: json.dumps(self.hotels()))
        legacy.planner_agent = SimpleNamespace(run=lambda _: self.draft())
        return legacy
