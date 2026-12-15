"""Typed travel data from the AMap MCP server."""

import asyncio
from functools import lru_cache
import json
import os
import shutil

from fastmcp import Client
from fastmcp.client.transports import StdioTransport

from ..config import get_settings
from ..models.schemas import Attraction, Hotel, Location, WeatherInfo
from ..trip_trace import span


class TravelToolError(RuntimeError):
    """The provider did not return usable data."""


def rows(payload, keys):
    if isinstance(payload, list):
        return [item for item in payload if isinstance(item, dict)]
    if isinstance(payload, dict):
        for key in keys:
            if isinstance(payload.get(key), list):
                return rows(payload[key], keys)
        for key in ("data", "result", "value"):
            if key in payload:
                return rows(payload[key], keys)
    raise TravelToolError("unexpected map response")


def location_for(value):
    try:
        if isinstance(value, str):
            longitude, latitude = map(float, value.split(","))
        else:
            longitude, latitude = float(value["longitude"]), float(value["latitude"])
    except (KeyError, TypeError, ValueError):
        return None
    if -180 <= longitude <= 180 and -90 <= latitude <= 90 and (longitude, latitude) != (0, 0):
        return Location(longitude=longitude, latitude=latitude)
    return None


def text_field(record, key):
    value = record.get(key)
    return value.strip() if isinstance(value, str) else ""


def temperature(record, field):
    value = record.get(field)
    if type(value) is int:
        return value
    try:
        return int(text_field(record, field).replace("℃", "").replace("°C", ""))
    except ValueError:
        return None


class AmapTripTools:
    @staticmethod
    @lru_cache(maxsize=1)
    def client():
        key = get_settings().amap_api_key
        npx = shutil.which("npx.cmd") or shutil.which("npx")
        if not key or not npx:
            raise TravelToolError("map service configuration is incomplete")
        env = {"AMAP_MAPS_API_KEY": key}
        if cache_directory := os.getenv("npm_config_cache"):
            env["npm_config_cache"] = cache_directory
        transport = StdioTransport(
            command=npx, args=["-y", "@amap/amap-maps-mcp-server@0.0.8"],
            env=env, keep_alive=False,
        )
        return Client(transport, timeout=12, init_timeout=15)

    async def _call(self, tool, arguments):
        try:
            keys = ("city", "keywords", "citylimit", "id")
            with span("tool", tool, {key: arguments[key] for key in keys if key in arguments}):
                async with self.client() as client:
                    result = await client.call_tool(tool, arguments)
                data = result.data if result.data is not None else result.structured_content
                if data is None and result.content:
                    data = getattr(result.content[0], "text", None)
                return json.loads(data) if isinstance(data, str) else data
        except Exception as error:
            raise TravelToolError("map service call failed") from error

    async def _search(self, city, keyword):
        data = await self._call("maps_text_search", {"city": city, "keywords": keyword, "citylimit": "true"})
        return rows(data, ("pois", "results"))

    async def search_attractions(self, city, keyword):
        detail_slots = asyncio.Semaphore(4)

        async def verified_place(row):
            poi_id, name = text_field(row, "id"), text_field(row, "name")
            if not poi_id or not name:
                return None
            location = location_for(row.get("location"))
            if not location:
                try:
                    async with detail_slots:
                        detail = await self._call("maps_search_detail", {"id": poi_id})
                except TravelToolError:
                    return None
                if not isinstance(detail, dict) or text_field(detail, "id") != poi_id:
                    return None
                row = {**row, **detail}
                location = location_for(row.get("location"))
            if not location:
                return None
            return Attraction(
                poi_id=poi_id, name=text_field(row, "name") or name, address=text_field(row, "address"),
                location=location, category=text_field(row, "type") or "景点",
                visit_duration=90, ticket_price=50, description="游览时长为建议值，门票为预算预留，实际票价待确认。",
            )

        # Keep this session open while detail lookups share it.
        try:
            async with self.client():
                candidates = await self._search(city, keyword)
                unique = {text_field(row, "id"): row for row in candidates if text_field(row, "id")}
                places = await asyncio.gather(*(verified_place(row) for row in list(unique.values())[:12]))
        except Exception as error:
            raise TravelToolError("map search failed") from error
        return [place for place in places if place is not None]

    async def search_hotels(self, city, keyword):
        result = {}
        for row in await self._search(city, keyword):
            poi_id, name = text_field(row, "id"), text_field(row, "name")
            if poi_id and name:
                result[poi_id] = Hotel(
                    name=name, address=text_field(row, "address"),
                    location=location_for(row.get("location")), type=text_field(row, "type") or "酒店",
                    price_range="价格与房态待确认",
                )
        return result

    async def forecasts(self, city):
        data = await self._call("maps_weather", {"city": city})
        if isinstance(data, dict) and "forecasts" in data:
            groups = rows(data, ("forecasts",))
            if groups and all("casts" in group for group in groups):
                data = [row for group in groups for row in rows(group, ("casts",))]
            else:
                data = groups
        result = []
        for row in rows(data, ("casts",)):
            day, condition = text_field(row, "date"), text_field(row, "dayweather")
            if day and condition:
                result.append(WeatherInfo(
                    date=day, day_weather=condition, night_weather=text_field(row, "nightweather"),
                    day_temp=temperature(row, "daytemp"), night_temp=temperature(row, "nighttemp"),
                    wind_direction=text_field(row, "daywind"), wind_power=text_field(row, "daypower"),
                ))
        return result
