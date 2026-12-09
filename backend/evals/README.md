# 行程评测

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
