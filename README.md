# bingo-travel 智能旅行助手

一个基于 Java 21 和 Vue 3 构建的旅行规划系统，围绕景点搜索、天气查询、酒店推荐与行程规划四类任务组织协作流程，生成可编辑、可导出的完整旅行方案。

## 项目概述

系统接收用户输入的目的地、出行日期、交通方式、住宿偏好和兴趣标签，通过多智能体协作生成多日行程。项目通过高德 Web 服务接入地图搜索、天气查询和路线相关能力，并在前端完成预算展示、地图可视化、结果编辑与 PDF/图片导出。

本项目适合作为一个完整的多智能体应用示例，覆盖了从请求建模、Agent 编排、外部工具接入，到前端展示与结果导出的完整链路。

## 核心能力

原 Python 版的评测与报告生成方式见[行程评测](backend/evals/README.md)。
原 Python 版的知识库导入与评测见[场馆知识库](backend/knowledge/README.md)。

- 基于多智能体协作生成多日旅行计划
- 支持景点搜索、天气查询、酒店推荐与行程整合
- 通过高德 Web 服务 获取候选 POI、可核验坐标和天气预报
- 使用带来源的场馆资料校验开放和预约规则，支持闭馆局部重排
- 提供地图展示、景点标注与日内路线连线
- 支持预算汇总、行程编辑与结果导出
- 支持接入 Unsplash 图片服务增强结果展示

## 系统架构

### 后端

- Spring Boot 3.5.16、Spring MVC 和内嵌 Tomcat 提供 HTTP 接口，Gson 处理 JSON
- LangGraph4j 1.9.15 编排需求解析、并行查询、知识检索、规划校验和单次修复，查询节点内使用 `CompletableFuture`
- LangChain4j 1.25.0 调用兼容 OpenAI 的聊天模型，本地 BGE 中文模型为景点资料生成向量。高德与 Unsplash 使用 `HttpClient`
- 模型只选择候选 ID，后端补全已验证的地点和坐标

### 前端

- `Vue 3 + TypeScript + Vite` 构建单页应用
- `Ant Design Vue` 负责界面组件与交互布局
- `AMap JS API` 负责地图可视化
- 支持表单草稿恢复、行程编辑、图片/PDF 导出

## 行程规划流程

1. **景点 · 有界 ReAct**。先用用户偏好查候选，结果为空时由模型决定是否改写一次关键词。坐标缺失时根据 POI ID 查询详情，核验成功后才纳入候选。
2. **天气 · 工具查询与日期校验**。查询失败时重试一次，将有效预报按日期匹配到行程。缺失预报以待确认状态显示。
3. **酒店 · 规则排序与回退查询**。优先按住宿偏好查找，空结果时改用通用酒店关键词。候选价格和房态待确认。
4. **景点知识检索**。按城市、场馆和出行日期筛选资料。向量与关键词混合排序，规划和修复时传入匹配的原文片段。闭馆由结构化规则校验。
5. **规划 · Plan-and-Solve 与规则 Reflection**。生成逐日 POI ID 后检查日期、候选范围和景点重复。模型最多修复一次有问题的日期，其余日期保留。仍有问题时根据可核验候选补排。

## 技术栈

- Frontend: Vue 3, TypeScript, Vite, Ant Design Vue, AMap JS API
- Backend: Java 21, Spring Boot, MyBatis-Plus, PostgreSQL, Flyway, Spring Data Redis (Lettuce), LangChain4j, LangGraph4j, Gson
- Tool Integration: JDK HttpClient, AMap Web Service
- External Services: AMap, Unsplash
- LLM Provider: OpenAI-compatible Chat Completions

## 目录结构

```text
.
├── backend
│   ├── src/main/java/travel    Java 接口、外部服务、规划器、场馆规则与预算
│   ├── src/test/java/travel    本地 HTTP 集成测试
│   ├── knowledge              场馆清单和资料
│   ├── pom.xml
│   ├── run-java.ps1
│   ├── app                    保留的 Python 版
│   └── evals                  原评测工具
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

### 1. 启动 Java 后端

需要 JDK 21 和 Maven 3.9+。Java 服务独立运行，无需 Python 环境。已有 `backend/.env` 时直接复用，首次配置请从 `.env.example` 复制并填写高德 Web 服务密钥。前端地图使用单独的 JS API 密钥。

Windows PowerShell 在项目根目录运行以下命令。脚本优先使用 `backend/.tools` 中解压的 `jdk21*` 和 `apache-maven-*`，也支持系统 `JAVA_HOME` 与 PATH 中的 Maven。首次构建会从 Maven Central 下载依赖和中文模型。

```powershell
cd backend
.\run-java.ps1 -Test
.\run-java.ps1
```

也可在安装 Maven 的环境中运行以下命令。

```bash
cd backend
mvn test
mvn spring-boot:run
```

测试在回环地址随机端口启动临时服务，用模拟数据验证 API、局部修复和降级，无需真实密钥。开发时请只启动一个后端，Java 版和原 `run.py` 默认都使用 8000 端口。

#### PostgreSQL 行程历史和 Agent 长期偏好

在已有 PostgreSQL 实例中创建一个业务数据库，或复用已有数据库。将下面三项写入本地 `backend/.env`，替换为实际地址和账号。账号需要能创建并管理独立的 `bingo_history` schema。首次启动时 Flyway 执行 `backend/src/main/resources/db/migration` 下的版本迁移。业务库无须 pgvector，和知识库配置 `RAG_DATABASE_URL` 相互独立。

```dotenv
TRAVEL_DB_URL=jdbc:postgresql://127.0.0.1:5432/bingo_travel
TRAVEL_DB_USER=bingo
TRAVEL_DB_PASSWORD=填写本地密码
```

未设置 URL 时仍支持临时规划，结果只存放在当前标签页。已配置 URL 时应先启动数据库，连接或迁移失败会阻止服务启动，避免历史记录静默丢失。若本机已有 `backend/.tools/pg/data` 便携实例，可在 backend 目录执行 `.\run-postgres.ps1`，该实例仅监听 127.0.0.1:55433。该脚本不会创建新库。请备份业务数据，勿删除该目录。程序、数据库、口令和本地配置不随 Git 提交。

**使用方式**

- 生成成功后，导航栏的「历史行程」可分页查看。保存编辑会新增版本，旧版可以预览并恢复为最新版本。更新或删除时校验版本号，冲突返回 HTTP 409。删除行程会同时删除关联版本。
- 首页可沿用上次的交通、住宿和兴趣标签。显式输入优先，空标签列表表示无兴趣偏好。关闭「记住」会跳过本次记忆读写；「清除记忆」删除已存偏好，保留独立的行程记录。自由文本不进入长期偏好，但生成结果可能包含饮食等要求。
- 当前为匿名浏览器模式，按服务器生成的 HttpOnly Cookie 隔离，凭据有效期 365 天。请固定使用同一主机名，清除 Cookie 或更换浏览器后无法找回原记录。共享浏览器的使用者可访问同一历史。生产环境应增加账号认证并使用 HTTPS。

**存储与一致性**

MyBatis-Plus 处理行程主表读写，按所有者和更新时间建立索引。每个版本的快照存入 JSONB。模型和外部 API 调用在事务之外执行。Spring 事务原子保存行程主表、快照及可选偏好，编辑与恢复使用版本条件更新。长期偏好以 PostgreSQL 为准，Redis 用独立的版本键缓存 30 分钟。事务提交后才写缓存。读取时先查数据库中的当前版本，避免并发旧值回填后被继续使用。Redis 未启用或不可用时直接读取 PostgreSQL。

| 接口 | 功能 |
|---|---|
| GET /api/trip/history?page=1&size=10 | 分页查询，单页最多 50 条 |
| GET /api/trip/history/{id} | 读取最新快照，可传 version 查看指定版本 |
| PUT /api/trip/history/{id}?version=1 | 传入完整行程 JSON，更新可编辑字段 |
| POST /api/trip/history/{id}/restore?version=2&target=1 | 从版本 1 恢复，创建版本 3 |
| DELETE /api/trip/history/{id}?version=3 | 删除行程及版本 |
| GET 或 DELETE /api/trip/memory | 读取或清除长期偏好 |

API 客户端需保留 Cookie。生成接口支持 `use_memory=false`。启用数据库时返回额外字段 `history.id`、`history.version`。本地集成测试使用单独的测试库，设置 `TRAVEL_TEST_URL`（JDBC 地址，库名以 `_test` 结尾）、`TRAVEL_TEST_USER`、`TRAVEL_TEST_PASSWORD`，启动本地 Redis 后执行 `mvn test -Dtest=TripHistoryTest`。

#### Redis 地图缓存

在 `backend/.env` 设置 `REDIS_ENABLED=true`，重启后端。未设置时默认关闭。已有 Redis 可直接配置 `REDIS_HOST`、`REDIS_PORT`、`REDIS_DATABASE`、`REDIS_USERNAME`、`REDIS_PASSWORD` 和 `REDIS_SSL`。本地开发可在 backend 目录选择一种启动方式。

- Docker 环境运行 `docker compose -f compose.redis.yml up -d`。停止时使用 `docker compose -f compose.redis.yml down`。
- Windows 已安装 redis-server.exe，或已将便携版解压到 `.tools/redis/<版本目录>/` 时，在独立 PowerShell 窗口运行 `.\run-redis.ps1`。Ctrl+C 停止。脚本不安装系统服务。

两种开发配置均只将 6379 端口开放给本机，内存上限 128 MB，使用 allkeys-lru 淘汰，关闭持久化。开发配置未设密码，同机其他用户也可以访问。部署到共享环境时应使用专用实例、凭据和网络隔离。

行程及地图接口共用 Cache Aside 缓存。高德地点搜索缓存 6 小时，酒店候选 30 分钟，POI 详情 12 小时，天气 10 分钟。成功的空结果保留 60 秒。各类 TTL 额外增加 0 至 10% 的随机时间。API 错误不缓存。缓存键包含 `REDIS_PREFIX`、查询类型和参数摘要，修改前缀可隔离环境。路线、用户行程和模型回答不写入 Redis。

同一键首次未命中时使用带 25 秒租期的 Redis 锁，获取后再次检查缓存。Lua 校验持有者后原子写入并释放锁。其他请求最多等待约 2 秒再自行回源。连接或命令超时默认 350 毫秒，异常后 5 秒内直接访问高德。上游过慢、Redis 故障或锁被淘汰时可能有重复回源。

访问 `GET /api/cache/health` 检查 ready、disabled 或 degraded。hits 表示命中次数，empty_hits 是其中的空结果，loads 是持锁回源次数，waits 是发生锁竞争的请求数，bypasses 是超时或故障直连次数，errors 是 Redis 访问异常次数。计数按后端进程统计，重启归零。用本机独立测试实例执行 `mvn test "-Dredis.real=true" "-Dredis.port=6379"` 可验证并发、TTL 和异常回退，测试使用模拟高德数据。

#### Java 版配置与兼容范围

- 支持现有前端请求及下列 REST 接口。`/docs` 和 `/redoc` 返回静态接口说明。地图请求直接走高德 Web 服务，可用 `HTTPS_PROXY=http://host:port` 配置 HTTP 代理。
- `LLM_BASE_URL` 填兼容 OpenAI 的基础地址（通常以 `/v1` 结尾）。`LLM_TIMEOUT` 单位为秒。模型不可用时，用高德返回的候选补排，额外文字要求可能无法解析。高德不可用时返回待确认项和估算预算。
- 默认启用景点知识库。首次启动时导入 `knowledge/*/manifest.json` 和 Markdown，生成本地向量索引。可选读取已有 PostgreSQL 活动版本。配置、问答示例和资料更新方法见[Java 景点 RAG](backend/knowledge/JAVA-RAG.md)。
- 可选接入 [LvBanGPT 攻略](backend/knowledge/JAVA-RAG.md#lvbangpt-攻略)。在 backend 目录运行 `.\install-lvban.ps1` 下载到本地，重启后可通过原检索、问答和行程接口使用。仓库不包含 PDF。
- `TRIP_TIMING_ENABLED=true` 返回各规划阶段的 `Server-Timing`。环境变量优先于 `.env`。缺少 Unsplash 密钥时图片地址为 null。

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
- `HTTPS_PROXY`（可选）
- `HOST`
- `PORT`
- `CORS_ORIGINS`

### `frontend/.env`

- `VITE_API_BASE_URL`
- `VITE_AMAP_WEB_JS_KEY`

## API 概览

主要接口包括：

- `GET /api/rag/health` 查看索引状态
- `POST /api/rag/search` 检索景点资料
- `POST /api/rag/ask` 生成带引用的景点回答
- `POST /api/trip/plan` 生成旅行计划
- `GET /api/trip/health` 检查旅行规划服务状态
- `GET /api/map/poi` 搜索景点信息
- `GET /api/map/weather` 查询天气信息
- `POST /api/map/route` 获取路线规划结果
- `GET /api/poi/photo` 获取景点展示图片
- `GET /api/poi/search` 搜索地点
- `GET /api/poi/detail/{poi_id}` 查询地点详情
- `GET /health` 和 `GET /api/map/health` 检查服务状态

## 适用场景

- 多智能体应用开发示例
- Java 并发查询与故障恢复示例
- 前后端分离的智能体产品原型
- 旅行规划与地图服务集成类项目展示

## License

See [LICENSE.txt](LICENSE.txt).
