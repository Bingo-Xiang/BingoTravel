# 场馆知识库和 RAG

## 知识库与评测集

- `shanghai/manifest.json` 和 `shanghai/sources/` 是应用使用的知识库。当前收录上海八个场馆的九份官方资料整理稿。每条来源包含场馆标识、别名、官方链接、核验日期、规则适用区间和优先级。
- `../evals/rag_cases.json` 是独立的评测集。测试程序将合成场馆资料装载到指定的评测数据库，用这些用例核对正确的证据、开放状态和预期行程。正式库导入命令只使用上海资料目录。

## 部署与入库

在项目根目录启动 PostgreSQL/pgvector。先在本机设置 `RAG_DB_PASSWORD`。数据库默认监听 `127.0.0.1:55432`，数据写入 Docker 命名卷。也可连接已经启用 pgvector 的 PostgreSQL。

```powershell
docker compose -f compose.rag.yml up -d --wait
```

在 `backend/.env` 中给 `RAG_DATABASE_URL` 填写本地连接串，用户名 `binggo`，数据库 `binggo_travel`。密码中的特殊字符需要按 URL 编码。安装后端依赖，在 `backend` 目录执行：

```powershell
python -m app.rag.ingest import knowledge/shanghai/manifest.json
python -m app.rag.ingest list
python -m app.rag.ingest search 上海 shm-east 2026-12-16 "数字馆预约"
```

首次导入会下载 BGE-small-zh-v1.5 的 ONNX 模型。模型在本机 CPU 上运行，缓存默认位于 `backend/.rag-cache`。导入成功后，在 `backend/.env` 设置 `RAG_ENABLED=true`，重启后端。行程结果页会展示证据支持的参观须知与可点击来源。

## 资料维护

用 Markdown 或文本编写资料，按来源填入清单。开放、闭馆和预约约束应由维护者根据原文录入。周一用 `weekdays: [0]` 表示，`exceptions` 可以填写要跳过的日期。短期公告单独建来源并给更高的优先级。两条同优先级规则冲突时，行程标记待确认。普通规则只在清单的核验区间内生效。定期核验官网，再更新适用日期。

相同内容可重复导入。修改清单中的资料元数据或正文后，导入会创建新版本，并在事务中切换活动版本。旧版本可以查询，重新导入旧文件也可以回退。归档命令使来源退出检索，保留历史记录。

```powershell
python -m app.rag.ingest history shm-east
python -m app.rag.ingest archive source-id
```

## 行程如何使用 RAG

场馆 ID 或不含歧义的名称用来匹配候选，再按城市、馆区和日期过滤。中文关键词与 pgvector 余弦检索使用 RRF 合并。正文片段供模型参考，适用的结构化规则由后端执行。闭馆场馆从对应日期的安排和规则兜底中排除。同日需要修复时继续沿用 LangGraph 已实现的局部重排，其余日期保留。日期失效、场馆不匹配或检索服务暂不可用时，结果标记待确认。

## 对照评测

给本地评测命令设置 `RAG_EVAL_DATABASE_URL`，指向独立的 PostgreSQL 数据库。默认使用可复现的模拟模型和地图候选，真实运行 pgvector 检索和 LangGraph 规划校验。加 `--live-model` 会调用项目配置的模型，消耗 API 用量。在 `backend` 目录运行：

```powershell
python -m evals.rag_runner --strict --output ../.eval-results/rag-comparison.json --markdown ../.eval-results/rag-comparison.md
```

报告记录任务通过率、Recall@5、引用正确率和覆盖率、检索及请求 P95，以及每条场景的实际证据 ID。关闭 RAG 时没有引用结果，引用正确率显示为缺省。原有的 12 条行程回归继续验证接口和工具失败处理。
