# Iteration 8.1 — 企业级 RAG 检索相关性优化

> 状态：已实现并通过单元测试 + 本地 Elasticsearch 8.15.3 实测校准；端到端 HTTP 复测需在配置了 Embedding Provider 的应用实例上完成。  
> 基线分支：`feature/iteration-8-enterprise-rag`（commit `2b8931a`）  
> 实现分支：`feature/iteration-8-enterprise-rag-search-optimization`  
> 关联文档：[Iteration 8 — 企业级 RAG](./ITERATION-8-ENTERPRISE-RAG.md)、[RAG-DESIGN.md](../RAG-DESIGN.md)

## 1. 问题现象与复现

复现命令：

```bash
curl -X POST 'http://localhost:8080/api/ops/knowledge/search' \
  -H 'accept: */*' -H 'Content-Type: application/json' \
  -d '{"query": "知识库中ES故障排查有哪些文档","serviceName": "ticket-order","topK": 0}'
```

返回了 1 条 `Redis.md` 片段（`score` 约 0.032），与「ES 故障排查」无关。期望：知识库没有 ES 相关文档时返回空结果并明确告知，而不是硬凑一条。

## 2. 根因分析（四项叠加）

| # | 位置 | 问题 |
|---|---|---|
| 1 | `ElasticsearchKnowledgeIndex.search()` kNN 分支 | 没有 `similarity` 门槛，固定召回 `candidateK=30` 个最近邻，相似度再低也会进入 RRF |
| 2 | `ElasticsearchKnowledgeIndex.search()` 词法分支 | `operator: "or"` + 索引使用 standard analyzer（无 IK 插件），中文被切成单字，几乎每个 chunk 都能命中；实测该 query 命中 **113/114** 个 chunk（`max_score=11.26`） |
| 3 | RRF 融合 | `1/(60+rank)` 只看排名不看原始分，无任何 min score / min similarity 过滤，两路噪声都会变成最终 hit |
| 4 | `KnowledgeDocumentService.search()` | `topK=0` 被 `Math.max(1, Math.min(topK, maxTopK))` 静默改成 1，HTTP 接口也没有 1..10 校验，与 AI 工具路径（`OpsAiTools:35` 已校验 1..10）不一致 |

另外核实到：`aiops-knowledge-v2` 当前只有 3 篇 Redis 文档（Redis.md 100 chunks、Redis-3.md 12、Redis-2.md 2 条记录 / 1 chunk 有效），`service_name` 全为空，**没有任何 ES 故障排查文档**。所以该 query 的正确结果就是「无命中」。

## 3. 方案与实现

### 3.1 向量分支：kNN 相似度门槛

`knn` 增加 `"similarity": properties.getMinSimilarity()`，默认 **0.72**（ES cosine 得分，等价 cos ≥ 0.44）。低于门槛的候选在 ES 侧就被丢弃，不进入 RRF。

### 3.2 词法分支：最小匹配比例 + 最低分

- `multi_match` 增加 `"minimum_should_match": "80%"`（常量 `ElasticsearchKnowledgeIndex.LEXICAL_MINIMUM_SHOULD_MATCH`）。
- `_search` 顶层增加 `"min_score": properties.getMinLexicalScore()`，默认 **2.5**。
- 两路过滤后都为空 → `hits: []`。

### 3.3 `topK` 严格校验

`KnowledgeDocumentService.resolveTopK(Integer, KnowledgeProperties)`：
- `null` → `defaultTopK`（5）
- `< 1` 或 `> maxTopK`（10）→ `IllegalArgumentException` → 全局异常处理返回 HTTP 400 `INVALID_ARGUMENT`
- 不再静默钳制，与 AI 工具参数校验口径一致。

### 3.4 空结果显式表达

搜索响应新增：
- `matched: true|false`
- 空结果时附带 `note`：`No knowledge chunk passed the relevance thresholds (minSimilarity=0.72, minLexicalScore=2.5); the knowledge base may not contain documents covering this query.`

这样 Agent 侧的「无证据不得伪造引用」规则才真正有触发条件（此前检索层永远返回结果，该规则形同虚设）。

### 3.5 配置项

`application.yml` 的 `ops.knowledge` 下新增：

```yaml
min-similarity: ${OPS_KNOWLEDGE_MIN_SIMILARITY:0.72}
min-lexical-score: ${OPS_KNOWLEDGE_MIN_LEXICAL_SCORE:2.5}
```

设为 `0` 即关闭对应分支门槛（回滚用）。

## 4. 阈值校准记录（本地 ES 8.15.3，114 chunks / 3 篇 Redis 文档）

### 4.1 `minimum_should_match`：70% 不够，取 80%

命中 chunk 数（size=30，仅词法分支）：

| 查询 | 无 msm | 70% | 80% | 100% |
|---|---:|---:|---:|---:|
| 知识库中ES故障排查有哪些文档（用户用例） | 113 | 0 | 0 | 0 |
| ES 故障排查 | 11 | **11（最高 7.24）** | **0** | 0 |
| MySQL 死锁排查 | 2 | 2 | 0 | 0 |
| Redis 慢查询 | 73 | 31 | 12 | 1 |
| redis 连接超时 | 97 | 29 | 11 | 3 |
| Redis 内存使用率高怎么排查 | 109 | 4 | 2 | 0 |
| Redis 持久化 RDB AOF | 82 | 3 | 3 | 0 |
| Redis 大key 排查 | 99 | 27 | 8 | 3 |

- 70% 时「ES 故障排查」仍漏出 11 条 Redis 命中（`es/故/障/排/查` 5 个 token 命中 4 个即可）。
- 100% 时真实查询「Redis 内存使用率高怎么排查」「Redis 持久化 RDB AOF」直接 0 命中，过严。
- **取 80%**：用户用例与「ES 故障排查」均为 0，真实查询保留 2~12 条。

### 4.2 `min_lexical_score`：取 2.5，只做长尾裁剪

BM25 分数随命中词数累加，绝对阈值不能按多词查询的分数定：

| 类型 | 查询示例 | 最高分 |
|---|---|---:|
| 单词精确查（必须保留） | bigkey / RDB / AOF / fork / maxmemory / INFO / OOM | 4.16 / 3.65 / 4.23 / 4.25 / 4.29 / 3.95 / 3.0 |
| 相关多词查询 | Redis 慢查询 / redis 连接超时 / Redis 主从同步延迟 | 7.97 / 8.31 / 12.49 |
| 弱相关噪声 | JVM 内存溢出排查（6.19，1 条）/ ticket-order 接口超时（5.86，1 条） | 6.19 |

若把 `min_lexical_score` 定到 6~7 来挡噪声，会同时杀掉 bigkey / RDB / OOM 这类最该由词法分支兜住的精确查询。因此默认 **2.5**：只裁掉 2.0~2.5 的长尾，中文精度主要靠 80% 匹配比例兜底。若语料整体为中文长 query、且确认不用单词查，可上调到 5~7。

### 4.3 `min_similarity`：取 0.72

- chunk 之间自相似 0.9993；同文档语义相近 chunk 0.81~0.90；同文档相邻 chunk 约 0.70~0.72。
- ES 8.15.3 实测 `knn.similarity` 参数生效：以某 chunk 向量为查询，`similarity=0.95` 返回 1 条、`0.85` 返回 1 条、`0.72` 返回 4 条（0.999 / 0.903 / 0.898 / 0.868）。
- 0.72 对应 cos ≥ 0.44，能挡住跨主题查询、保留同主题不同 chunk；**该值基于 chunk 向量校准，建议在配置了真实 Embedding Provider 后用真实查询再微调一次**（`OPS_KNOWLEDGE_MIN_SIMILARITY` 可直接调，无需改代码）。

### 4.4 实测：最终词法 DSL（与 Java 构造一致）

```json
{"size":30,"min_score":2.5,"_source":{"excludes":["embedding"]},
 "query":{"bool":{"must":[{"multi_match":{"query":"<query>","fields":["title^3","content","section_path"],
 "type":"best_fields","operator":"or","minimum_should_match":"80%"}}]}}}
```

| 查询 | 命中数 | max_score |
|---|---:|---:|
| 知识库中ES故障排查有哪些文档 | 0 | — |
| ES 故障排查 | 0 | — |
| Redis 慢查询 | 12 | 7.97 |
| redis 连接超时 | 11 | 8.31 |

## 5. 代码变更清单

| 文件 | 变更 |
|---|---|
| `src/main/java/com/example/aiops/config/properties/KnowledgeProperties.java` | 新增 `minSimilarity`（0.72）、`minLexicalScore`（2.5）及 getter/setter |
| `src/main/resources/application.yml` | `ops.knowledge` 新增 `min-similarity`、`min-lexical-score` 占位符 |
| `src/main/java/com/example/aiops/knowledge/ElasticsearchKnowledgeIndex.java` | 新增常量 `LEXICAL_MINIMUM_SHOULD_MATCH = "80%"`；词法 body 加 `minimum_should_match` 与顶层 `min_score`；kNN 加 `similarity` |
| `src/main/java/com/example/aiops/knowledge/KnowledgeDocumentService.java` | 新增 `resolveTopK()` 严格校验；新增 `searchResponse()` 输出 `matched` / `note`；两处返回统一走 `searchResponse()` |
| `src/test/java/com/example/aiops/knowledge/ElasticsearchKnowledgeIndexSearchTest.java`（新增） | 3 个用例：阈值参数写入请求体 + RRF 排序与分值；两路皆空返回空列表；阈值可配置 |
| `src/test/java/com/example/aiops/knowledge/KnowledgeDocumentServiceSearchTest.java`（新增） | 4 个用例：topK 默认值；topK=0/-1/11 抛异常、1/10 通过；空结果 `matched=false` + `note`；非空结果 `matched=true` 无 `note` |

## 6. API 行为变化

| 项 | 变更前 | 变更后 |
|---|---|---|
| `topK=0` / 负数 / >10 | 静默钳制到 1 或 10 | HTTP 400 `INVALID_ARGUMENT`，message：`topK must be between 1 and 10` |
| 无相关文档时 | 返回低分噪声 hit | `hits: []`，`matched: false`，带 `note` 说明阈值 |
| 有结果时 | 仅 `query/serviceName/retrieval/candidateDocumentLimitReached/hits` | 额外 `matched: true` |
| Agent `search_operational_knowledge` | 永远有结果 | 可能 `matched=false`，触发「无证据不得伪造引用」 |

## 7. 测试与验证

```bash
cd /Users/xieliang/Documents/ai-ops-agent
mvn -q -Dtest='ElasticsearchKnowledgeIndexSearchTest,KnowledgeDocumentServiceSearchTest,KnowledgeControllerTest,OpsAiToolsKnowledgeArgumentsTest' test
```

- 上述 4 个测试类全部通过（7 个新增用例 + 原有知识库/工具参数用例）。
- 真实 ES 8.15.3 验证：词法 DSL 与 kNN `similarity` 参数均按预期工作（见 §4.4、§4.3）。
- **未完成项**：应用当前未运行（8080 无监听），且本地未配置 `EMBEDDING_API_KEY`，无法在真实 Embedding 下复测完整 HTTP 链路。重启应用后应验证：
  1. 用户原命令返回 `{"matched": false, "hits": [], "note": "..."}`（或 HTTP 400，取决于 `topK` 是否仍为 0）。
  2. `topK` 省略或传 1~10 时，正常返回 `matched: true`。
  3. 「Redis 慢查询」等真实查询仍能召回 Redis.md 相关片段。

## 8. 已知限制与后续

1. **无 IK 中文分词**：词法分支仍是单字匹配 + 80% 比例兜底。残留误召回如「网络丢包排查」仍会命中 Redis-3.md 的「客户端与网络排查」章节（6 条，最高 11.71）——语义上属于网络排查，可接受但不精确。彻底解决需装 IK analyzer 并重建索引（本轮明确不做）。
2. **BM25 绝对阈值敏感**：`min_lexical_score` 只是长尾裁剪，不承担主要精度职责；不要为挡噪声把它调到 5 以上，否则单词精确查会失效。
3. **RRF 只看排名**：融合层仍不看原始分，两路过滤必须在 ES 查询阶段完成（本方案已如此实现）。
4. **知识库内容缺口**：`aiops-knowledge-v2` 目前只有 Redis 文档且 `service_name` 为空。要让「ES 故障排查」类问题有结果，需通过 `POST /api/ops/knowledge/documents/upload` 补录 ES 运维文档（建议带 `serviceName`）。
5. **阈值需用真实查询复校**：`min_similarity=0.72` 基于 chunk 向量校准，接入真实 Embedding Provider 后建议用 5~10 条代表性查询再确认一次。

## 9. 回滚

- 代码回滚：回到 `feature/iteration-8-enterprise-rag`（commit `2b8931a`）。
- 仅关闭门槛不改代码：`export OPS_KNOWLEDGE_MIN_SIMILARITY=0`、`export OPS_KNOWLEDGE_MIN_LEXICAL_SCORE=0`，重启应用即可恢复旧召回行为（`topK` 严格校验与 `matched/note` 字段仍在）。
