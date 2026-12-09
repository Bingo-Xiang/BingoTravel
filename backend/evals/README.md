# 行程评测

## 执行轨迹、真实模型与并发压测

以下命令从 `backend` 运行。报告和逐步轨迹保存在被 Git 忽略的 `.eval-results`。

**执行轨迹基准。** 新增 8 个用例。4 个只依赖模拟高德和规划模型，另外 4 个需要用独立的 `RAG_EVAL_DATABASE_URL` 连接 pgvector。完整测试走 FastAPI 正常接口和真实检索。报告逐项检查 POI 搜索参数、坐标来源、并行与前置依赖、非法请求零调用、含干扰资料的 Top 5、临时公告覆盖、局部修复、超时恢复与规则冲突。每个用例的所有断言通过才计为通过。

```powershell
python -m evals.agent_benchmark --output ../.eval-results/agent-benchmark.json --markdown ../.eval-results/agent-benchmark.md
python -m evals.agent_benchmark --tools-only
```

**真实模型 A/B。** 在同一批用例上交替测试 RAG 开关，固定地图输入和知识版本。可重复传入 `--case` 来限制用例和调用量。结果记录模型调用次数、提供方实际返回的输入输出 Token，以及有用量数据的调用数。该模式会使用模型 API。轨迹记录工具参数、阶段状态、耗时和检索来源 ID。模型输出、Prompt 和凭据均留在业务链路内。

```powershell
python -m evals.rag_runner --live-model --case special-closure --case reservation-notice --output ../.eval-results/rag-live-benchmark.json --markdown ../.eval-results/rag-live-benchmark.md
```

**HTTP 并发压测。** 在测试服务启动前设置 `TRIP_TIMING_ENABLED=true`，可通过 `Server-Timing` 读取各节点时间。每档并发先预热，再发送同一组城市和行程长度的请求。报告采集 P50/P95、吞吐、超时、网络错误、HTTP 错误和业务失败。业务成功要求响应包含正确日期、可核验的非空景点计划以及无重复或已闭馆景点。服务器阶段的 P95 使用实际出现该阶段的请求报告样本数，阶段时间可因并行而重叠。

```powershell
python -m evals.http_benchmark --base-url http://127.0.0.1:8000 --start-date 2026-12-15 --label current --concurrency 1 5 --requests 20 --warmup 2 --output ../.eval-results/http-benchmark.json --markdown ../.eval-results/http-benchmark.md
```

使用实际有效的出行日期。比较不同版本时固定模型、语料、运行环境、并发、请求数和预热条件。每档的请求数为 `--requests` 加 `--warmup`。调用真实服务前根据模型和地图配额选择测试规模。

## 兼容性回归

24 条独立场馆规则用例和 RAG 开关对照方式见[场馆 RAG](../knowledge/README.md#对照评测)。

| 版本标签 | 真实 API 的离线回放通过数 |
| --- | ---: |
| `BIngo-travel-eval` · HelloAgents 评测基线 | 6/12 |
| `BIngo-travel-langgraph` · 迁移外层编排 | 6/12 |
| `BIngo-travel-agents` · 优化四个角色 | 12/12 |

三个版本使用同一份数据集，每例执行三次。第三版通过了天气超时、酒店无结果、景点无结果、模型输出格式错误、未知景点和跨日重复这六项原版失败用例。

在 `backend` 目录运行。默认模式通过 FastAPI TestClient 调用真实行程接口，使用固定的模拟工具结果和模型输出。用例覆盖行程及天气日期、候选景点真实性、去重、预算、缺失数据和模型错误。

```powershell
python -m evals.runner --repeat 3 --output ../.eval-results/baseline.json
python -m evals.runner --repeat 3 --compare ../.eval-results/baseline.json --output ../.eval-results/current.json --markdown ../.eval-results/comparison.md
```

报告中记录 Git 提交、数据集哈希、通过用例、P50/P95 请求耗时与失败检查。每个用例的全部重复均通过，才计为通过。使用 `--strict` 可以将失败转换成非零退出码。基线和对比报告使用同一套用例、模式、日期和重复次数。

运行真实服务后可使用 `--base-url` 测量端到端请求。真实模式只运行可自然触发的场景，并用 POI ID 和坐标完整性作为基本检查。该检查与离线模式的工具数据比对精度不同。真实模式会调用项目配置的模型和地图服务。

```powershell
python -m evals.runner --base-url http://localhost:8000 --start-date 2026-12-14 --repeat 3 --output ../.eval-results/live.json
```

将示例日期改成两版都可运行的实际出发日期。比较真实时延时保持模型配置、并发、运行环境和日期一致。离线耗时包含测试客户端开销，只用于本地复现。

要重建原版报告，可从仓库根目录另建工作树，在其中按 README 安装对应依赖并运行相同命令。将输出 JSON 传给当前版本的 `--compare`。

```powershell
git -c core.autocrlf=false worktree add --detach ../binggo-travel-eval-baseline BIngo-travel-eval
```

当前版本的适配器和局部修复测试可在 `backend` 中执行。

```powershell
python -m unittest evals.test_workflow -v
```
