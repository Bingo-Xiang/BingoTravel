"""Travel planning endpoints."""

import logging

from fastapi import APIRouter, HTTPException

from ...agents.trip_planner_agent import get_trip_planner_agent
from ...config import get_settings
from ...models.schemas import TripPlanResponse, TripRequest

router = APIRouter(prefix="/trip", tags=["旅行规划"])
logger = logging.getLogger(__name__)


@router.post("/plan", response_model=TripPlanResponse, summary="生成旅行计划")
async def plan_trip(request: TripRequest):
    try:
        plan = await get_trip_planner_agent().plan_trip(request)
    except Exception as error:
        logger.error("Trip planning failed (%s)", type(error).__name__)
        raise HTTPException(status_code=500, detail="行程生成失败，请稍后重试") from error
    return TripPlanResponse(success=True, message="旅行计划已生成", data=plan)


@router.get("/health", summary="检查行程服务配置")
async def health_check():
    if not get_settings().amap_api_key:
        raise HTTPException(status_code=503, detail="地图服务未配置")
    return {
        "status": "healthy",
        "service": "trip-planner",
        "planner_agent": "LangGraph",
        "sub_agents": ["search_attractions", "lookup_weather", "search_hotels", "plan"],
        "tools_count": 3,
    }
