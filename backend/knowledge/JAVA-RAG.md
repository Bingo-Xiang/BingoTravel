# 景点知识库

在 `backend` 目录启动 Spring Boot。默认使用仓库内的 Markdown 和本地量化 BGE 中文模型，无需 Python、Docker 或远端嵌入服务。聊天生成使用 `LLM_MODEL_ID`、`LLM_BASE_URL` 和 `LLM_API_KEY`。启用生成时，问题和检索片段会发往配置的模型服务。

## 验证检索和问答

以下命令在 PowerShell 中运行。日期固定在示例资料的有效期内。

```powershell
$base = 'http://localhost:8000/api/rag'
Invoke-RestMethod "$base/health"
$body = [Text.Encoding]::UTF8.GetBytes('{"city":"上海","venue_name":"上博东馆","date":"2026-12-21","question":"常设展需要预约吗？","top_k":2}')
Invoke-RestMethod "$base/search" -Method Post -ContentType 'application/json' -Body $body | ConvertTo-Json -Depth 8
Invoke-RestMethod "$base/ask" -Method Post -ContentType 'application/json' -Body $body | ConvertTo-Json -Depth 8
```

- `health` 返回 ready、disabled 或 unavailable，以及资料数、片段数和缓存命中状态。关闭或索引不可用时，查询接口返回 503。
- `search` 返回 `data.hits`，含原文、来源链接、审核日期、有效期、修订号、片段 ID 和排序分。排序分不能解释为可信度概率。
- `ask` 返回 `data.answer`、`citations`、`mode`。generated 表示引用 ID 均在当次检索结果中，这项检查无法证明回答中每句话都正确。extractive 表示模型未配置、调用失败或引用不合法，展示资料原文。no_evidence 表示没有匹配的有效资料。insufficient 表示模型认为证据不足。
- 请求须填写 city、date 和 question。问题最多 500 字。top_k 范围 1 至 10，默认 4。建议明确提供 venue_name 或 poi_id，尤其在同名场馆、多分馆或资料覆盖有限时。未提供时尝试识别问题中的已知场馆，无法唯一识别时在全城有效资料中排序。

## 导入与更新

结构化示例有 8 个上海场馆、9 份资料。常规资料有效期截至 2026-12-31。历史公告仅在公告日期内生效。更新资料前请核对场馆公告，避免直接延长旧资料有效期。

1. 在 `knowledge/<城市目录>/sources/` 新建 UTF-8 Markdown。按主题使用二级标题，例如开放时间、票务、交通、无障碍。每段应能独立阅读。
2. 参照 [上海清单](shanghai/manifest.json) 在同城 manifest.json 数组中添加记录。提供全局唯一 id、city、venue_id、venue_name、aliases、可选 poi_ids、title、url、reviewed_on、valid_from、valid_until、相对路径 file 和 rules。同一场馆的不同公告共享 venue_id。不同分馆分别设置 ID。
3. rules 的 effect 支持 open、closed、reservation、advisory。weekdays 从周一的 0 到周日的 6，exceptions 列出不适用日期。开放规则按来源 priority 取高优先级，同级冲突则提示待确认。
4. 重启后端并查看 health。启动时读取当前快照，按二级标题切分，长段每块 380 字符、相邻重叠 60 字符。模型与输入内容的 SHA-256 指纹变化时重建缓存。删除清单记录再重启即可撤下资料。缓存损坏时自动重建，不能写入时保留内存索引。

| 环境变量 | 默认值 | 用途 |
|---|---|---|
| RAG_ENABLED | true | false 时关闭检索 |
| RAG_KNOWLEDGE_DIR | knowledge | 本地资料根目录 |
| RAG_CACHE_DIR | .rag-cache | 本地向量缓存，勿提交 |
| RAG_DATABASE_URL | 空 | 可选 PostgreSQL 连接串，读取已有活动版本和对应正文 |

配置数据库后，Java 使用 JDBC 在启动时读取 [原知识库](README.md) 的活动版本及分块，并在本地重新编码。原数据库初始化和写入工具仍由 Python 提供。检索在内存中精确扫描，适合当前小型语料，未使用数据库向量索引。更新数据库后需重启刷新快照。

## 规划如何使用证据

LangGraph4j 在高德候选查询完成后按城市、POI ID、规范化场馆名或别名及日期筛选。LangChain4j 本地生成 512 维向量，按 70% 余弦相似度与 30% 单字和双字词项覆盖率排序。每个场馆最多两段，每次规划最多 16 段。局部修复会排除已占用景点和无关日期。结构化规则独立执行闭馆校验。行程结果中 `venue_evidence` 仅保留已安排场馆且日期适用的片段，`venue_notices` 和 `sources` 沿用前端原有格式。

运行 `mvn test` 或 `.\run-java.ps1 -Test` 验证检索、过期过滤、引用校验、缓存更新、模型故障回退和规划流程。

## LvBanGPT 攻略

数据来自 [LvBanGPT 的 dataset 目录](https://github.com/yaosenJ/LvBanGPT/tree/ead1e3e3f34cba05732a6560776c4bb924ace435/dataset)。本项目直接读取该版本的 126 份 PDF，涵盖城市、省份、景区和专题。未找到明确的再分发许可。原 PDF、抽取的正文、索引和上游代码不随 BingoTravel 发布。对外提供服务前请核对资料使用权限。

在 `backend` 目录运行 `.\install-lvban.ps1` 可将文件下载到 `.tools/lvban/dataset`，需要 Git 和数 GB 可用空间。已有该版本的攻略时，可设置 `LVBAN_DATASET_DIR` 指向其 dataset 目录。启动时自动发现文件，设置 `LVBAN_ENABLED=false` 可关闭。未下载文件时原场馆检索仍可用。

重启后查看 `GET /api/rag/health` 的 `lvban_pdfs` 和 `lvban_revision`。前者是发现的文件数。以下示例只检索本地攻略，改为 `/ask` 可生成带引用的回答。

```powershell
$body = [Text.Encoding]::UTF8.GetBytes('{"city":"北京","venue_name":"故宫","date":"2027-01-02","question":"故宫有哪些建筑特色？","top_k":3}')
Invoke-RestMethod 'http://localhost:8000/api/rag/search' -Method Post -ContentType 'application/json' -Body $body | ConvertTo-Json -Depth 8
```

Java 实现按目的地文件名匹配。PDFBox 按页提取文本，首次解析后保存到本地缓存。BM25 对中文双字词项初筛，再用本地 BGE 余弦相似度和 BM25 加权重排。问答最多取 3 段，行程最多为 6 个未匹配结构化资料的候选补充攻略。显式指定景点时要求正文命中景点名称。仅给 POI ID 时无法在 PDF 中匹配。支持可提取文本的 PDF，不含 OCR。

攻略片段标注 `kind=historical_guide`，附原文件名、页码、链接和版本。涉及开放时间、票价等时效性关键词的问答跳过 PDF。行程中的 dates 表示关联行程日期，不能作为 PDF 的有效期。攻略不写入结构化规则、不改变闭馆校验。问答及规划启用远程模型后会发送相关片段，请留意模型服务的数据政策。

本地验证可执行 `mvn test "-Dlvban.real=true" "-Dlvban.audit=true"`。逐份检查会预热缓存并在 `target/lvban-audit.json` 记录包含中文正文的片段数量。测试不会请求真实聊天模型。
