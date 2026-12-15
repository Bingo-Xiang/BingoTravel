"""Focused regressions for the AMap adapter and graph repair behavior."""

from contextlib import asynccontextmanager
from datetime import date
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock

from app.models.schemas import TripRequest
from app.services.trip_tools import AmapTripTools

from .replay import TripReplay
from .runner import request_for


class TripWorkflowTest(unittest.IsolatedAsyncioTestCase):
    async def test_search_fetches_detail_and_skips_an_unverified_id(self):
        tools = AmapTripTools()

        @asynccontextmanager
        async def session():
            yield SimpleNamespace()

        tools.client = session
        tools._call = AsyncMock(side_effect=lambda tool, args: (
            {"pois": [{"name": "博物馆", "id": "correct"}, {"name": "未知景点", "id": "bad"}]}
            if tool == "maps_text_search" else {"id": "correct", "location": "121.43,31.2"}
        ))
        places = await tools.search_attractions("上海", "博物馆")
        self.assertEqual([(row.poi_id, row.location.longitude) for row in places], [("correct", 121.43)])
        self.assertEqual(tools._call.await_count, 3)
        self.assertEqual(tools._call.await_args_list[0].args[1]["citylimit"], "true")

    async def test_weather_adapter_accepts_official_forecast_format(self):
        tools = AmapTripTools()
        tools._call = AsyncMock(return_value={
            "city": "上海", "forecasts": [{"date": "2026-12-14", "dayweather": "小雨", "daytemp": "8"}],
        })
        weather = await tools.forecasts("上海")
        self.assertEqual((weather[0].day_temp, weather[0].night_temp), (8, None))

    async def test_repair_only_receives_the_failed_day_and_unused_candidates(self):
        payload = request_for({"city": "上海"}, date(2026, 12, 14))
        replay = TripReplay(payload, "duplicate_poi")
        replay.complete = AsyncMock(wraps=replay.complete)
        result = await replay.planner().plan_trip(TripRequest(**payload))
        calls = replay.complete.await_args_list
        self.assertEqual([call.args[0] for call in calls], ["plan", "repair"])
        self.assertEqual(calls[1].args[1]["dates"], ["2026-12-15"])
        self.assertEqual([item["id"] for item in calls[1].args[1]["attractions"]],
                         ["fixture-poi-3", "fixture-poi-4"])
        self.assertEqual([poi.poi_id for poi in result.days[0].attractions],
                         ["fixture-poi-1", "fixture-poi-2"])

    async def test_sparse_beijing_results_cover_seven_days_and_six_nights(self):
        payload = request_for({"city": "北京"}, date(2027, 1, 5))
        payload.update(travel_days=7, end_date="2027-01-11", accommodation="舒适型酒店")
        replay = TripReplay(payload, "happy")
        places = await replay.search_attractions("北京", "景点")
        replay.search_attractions = AsyncMock(side_effect=[places[:4], places[3:8], places[8:]])
        result = await replay.planner().plan_trip(TripRequest(**payload))
        self.assertEqual(len({p.poi_id for day in result.days for p in day.attractions}), 14)
        self.assertTrue(all(day.attractions and len(day.meals) == 3 for day in result.days))
        self.assertEqual(result.budget.total_hotels, 6 * 450)
        self.assertEqual(result.days[-1].lodging_cost, 0)
        self.assertEqual(result.budget.total_meals, 7 * 160)
        self.assertEqual(result.budget.total, 14 * 20 + 6 * 450 + 7 * 160 + result.budget.total_transportation)

    async def test_redistribute_when_first_days_exhaust_all_candidates(self):
        payload = request_for({"city": "北京"}, date(2027, 1, 5))
        payload.update(travel_days=7, end_date="2027-01-11")
        replay = TripReplay(payload, "happy")
        replay.pois = replay.pois[:7]
        result = await replay.planner().plan_trip(TripRequest(**payload))
        self.assertEqual([len(day.attractions) for day in result.days], [1] * 7)
        self.assertEqual(len({day.attractions[0].poi_id for day in result.days}), 7)
