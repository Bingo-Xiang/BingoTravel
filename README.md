# binggo-travel 智能旅行助手

一个基于 LangGraph 构建的旅行规划系统，采用 `Vue 3 + TypeScript + FastAPI` 前后端分离架构，围绕景点搜索、天气查询、酒店推荐与行程规划四类任务组织协作流程，生成可编辑、可导出的完整旅行方案。

## 项目概述

系统接收用户输入的目的地、出行日期、交通方式、住宿偏好和兴趣标签，通过多智能体协作生成多日行程。项目集成高德地图 MCP Server，以标准化方式接入地图搜索、天气查询和路线相关能力，并在前端完成预算展示、地图可视化、结果编辑与 PDF/图片导出。

本项目适合作为一个完整的多智能体应用示例，覆盖了从请求建模、Agent 编排、外部工具接入，到前端展示与结果导出的完整链路。

## 核心能力

版本评测与报告生成方式见[行程评测](backend/evals/README.md)。
部署、文档维护与 RAG 开关评测见[场馆知识库](backend/knowledge/README.md)。

- 基于多智能体协作生成多日旅行计划
- 支持景点搜索、天气查询、酒店推荐与行程整合
- 通过高德 MCP 获取候选 POI、可核验坐标和天气预报
- 使用带来源的场馆资料校验开放和预约规则，支持闭馆局部重排
- 提供地图展示、景点标注与日内路线连线
- 支持预算汇总、行程编辑与结果导出
- 支持接入 Unsplash 图片服务增强结果展示

## 系统架构

### 后端

- `FastAPI` 提供 API 服务与数据模型校验
- `LangGraph StateGraph` 组织并行查询、结构化规划、规则校验和局部修复
- `FastMCP` 异步调用高德地图 MCP Server
- 模型只选择候选 ID，后端补全已验证的地点和坐标

### 前端

- `Vue 3 + TypeScript + Vite` 构建单页应用
- `Ant Design Vue` 负责界面组件与交互布局
- `AMap JS API` 负责地图可视化
- 支持表单草稿恢复、行程编辑、图片/PDF 导出

## 行程规划流程

1. **景点 · 有界 ReAct**。先用用户偏好查候选，结果为空时由模型决定是否改写一次关键词。根据 POI ID 查询坐标，核验成功后才纳入候选。
2. **天气 · 工具查询与日期校验**。查询失败时重试一次，将有效预报按日期匹配到行程。缺失预报以待确认状态显示。
3. **酒店 · 规则排序与回退查询**。优先按住宿偏好查找，空结果时改用通用酒店关键词。候选价格和房态待确认。
4. **规划 · Plan-and-Solve 与规则 Reflection**。生成逐日 POI ID 后检查日期、候选范围和景点重复。模型最多修复一次有问题的日期，其余日期保留。仍有问题时根据可核验候选补排。

## 技术栈

- Frontend: Vue 3, TypeScript, Vite, Ant Design Vue, AMap JS API
- Backend: FastAPI, Pydantic, LangGraph
- Tool Integration: FastMCP, AMap MCP Server
- External Services: AMap, Unsplash
- LLM Provider: Compatible with OpenAI-style or other configured model endpoints

## 目录结构

```text
.
├── backend
│   ├── app
│   │   ├── agents
│   │   ├── api
│   │   ├── models
│   │   └── services
│   ├── requirements.txt
│   └── run.py
├── frontend
│   ├── src
│   │   ├── services
│   │   ├── types
│   │   └── views
│   ├── package.json
│   └── vite.config.ts
└── README.md
```

## 主要实现点

### 部分结果和估算费用

工具故障或缺少匹配结果时，行程保留已获取的数据，并在结果页列出待确认事项。预算汇总已知费用和按交通方式计算的估算费用。

### 前端结果页能力

结果页支持：

- 行程概览与预算展示
- 景点地图标注与路线连线
- 行程内容编辑与本地保存
- 图片与 PDF 导出

## 快速开始

### 1. 启动后端

```bash
cd backend
python -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
cp .env.example .env
python run.py
```

### 2. 启动前端

```bash
cd frontend
npm install
cp .env.example .env
npm run dev
```

### 3. 默认访问地址

- Frontend: `http://localhost:5173`
- Backend: `http://localhost:8000`
- API Docs: `http://localhost:8000/docs`

## 环境变量

### `backend/.env`

- `LLM_MODEL_ID`
- `LLM_API_KEY`
- `LLM_BASE_URL`
- `LLM_TIMEOUT`
- `AMAP_API_KEY`
- `UNSPLASH_ACCESS_KEY`
- `UNSPLASH_SECRET_KEY`
- `HOST`
- `PORT`
- `CORS_ORIGINS`

### `frontend/.env`

- `VITE_API_BASE_URL`
- `VITE_AMAP_WEB_JS_KEY`

## API 概览

主要接口包括：

- `POST /api/trip/plan` 生成旅行计划
- `GET /api/trip/health` 检查旅行规划服务状态
- `GET /api/map/poi` 搜索景点信息
- `GET /api/map/weather` 查询天气信息
- `POST /api/map/route` 获取路线规划结果
- `GET /api/poi/photo` 获取景点展示图片

## 适用场景

- 多智能体应用开发示例
- MCP 工具集成与共享实例设计示例
- 前后端分离的智能体产品原型
- 旅行规划与地图服务集成类项目展示

## License

See [LICENSE.txt](LICENSE.txt).
