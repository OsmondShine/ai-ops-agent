# AI Ops Agent — 企业级 RAG 设计与实现

> 状态：Iteration 8 核心链路已实现。具体能力与限制以当前分支源码和 CI 为准。  
> 主文档：[AI Ops Agent 架构主入口](./AI-OPS-AGENT-ARCHITECTURE.md)。

## 1. 定位与数据边界

RAG 只负责静态/半静态知识；它不替代实时运维工具。

| 信息 | 获取方式 | 例子 |
|---|---|---|
| 实时指标 | Prometheus Tool | QPS、错误率、P95、JVM Heap |
| 实时日志 | Elasticsearch Tool | 错误堆栈、异常模式 |
| 集群状态 | Kubernetes Tool | Pod、Events |
| 运维知识 | RAG | SOP、Runbook、架构文档、告警说明 |
| 历史经验 | RAG | 故障复盘、根因、修复验证 |

LLM 必须区分实时观测事实与知识背景。RAG 文档可能过期，不能作为当前集群状态的证据。

## 2. 实现架构

~~~text
Knowledge API / KnowledgeSearchTool
       |
       +-- Identity + RBAC + tenant/service/environment scope
       |
       +-- MySQL metadata + active-version + document ACL
       |
       +-- Markdown/Text chunker
       |
       +-- OpenAI-compatible Embedding API
       |
       +-- Elasticsearch dedicated dense_vector index
                    |                    |
                    +-- BM25 multi_match |
                    +-- filtered kNN ----+
                              |
                        RRF fusion
                              |
                    citation-bearing chunks
                              |
                         Agent LLM
~~~

MySQL 是知识文档元数据、版本状态和 ACL 的事实来源；Elasticsearch 是可重建的检索索引。向量索引不能作为授权事实来源。

## 3. 文档接入与版本

当前接入 API 接收 UTF-8 Markdown / 纯文本内容，不直接解析 PDF、DOCX、图片或扫描件。

每份逻辑文档由租户内 externalKey 标识。每次 ingest 创建递增版本：
- PROCESSING：预留版本，执行切分、Embedding 和 ES bulk index。
- ACTIVE：索引成功并成为当前版本。
- SUPERSEDED：被新版本替代。
- FAILED：摄取或索引失败。
- DELETED：逻辑删除。

旧 ACTIVE 版本在新版本成功索引前继续可检索。版本激活通过 MySQL 行锁和 current_version 单调检查，避免并发摄取导致旧版本覆盖新版本。索引失败时清理失败版本的向量文档；即使 ES 清理失败，MySQL active-version 过滤也会阻止孤儿 Chunk 被检索。

文档元数据：
- tenant_id、document_id、external_key、version。
- title、source_uri、service_name、environment、knowledge_type。
- content_hash、chunk_count、created_by、updated_by。
- required_permissions、allowed_user_ids。

当前 knowledgeType：SOP、RUNBOOK、INCIDENT、ARCHITECTURE、ALERT、OTHER。

## 4. Chunking 与 Embedding

KnowledgeChunker 按 Markdown 标题维护 section path，避免把标题层级丢失；识别 fenced code block，不把代码块中的 # 当成标题。大段文本按配置长度切分并保留 overlap。

默认值：
- chunk-size：1200 字符。
- chunk-overlap：150 字符。
- max-document-characters：200000 字符。
- Embedding：OpenAI-compatible /embeddings API。
- 默认模型：text-embedding-3-small，维度 1536。
- Embedding 按最多 32 个文本一批发送；向量维度和数值合法性均在入库前校验。

Embedding 模型、维度或 tokenizer 变更时，不可直接将旧向量写入新维度索引。应创建新的版本化 ES index，完整重建并验证后再切换。

## 5. Hybrid Retrieval 与排序

一次知识检索执行：
1. 校验当前调用者 OPS_KNOWLEDGE_READ。
2. MySQL 先按 tenant、active version、environment、service 选择候选文档。
3. Java ACL policy 要求调用者具备文档全部 requiredPermissions；allowedUserIds 为空表示租户内共享，否则必须包含当前 user。
4. 只将 MySQL 授权通过的 (document_id, version) 送入 Elasticsearch 查询过滤条件。
5. 执行 BM25 multi_match 和带相同过滤器的 dense_vector kNN。
6. 使用 Reciprocal Rank Fusion（RRF，常数 60）融合两路排序，去重后返回 Top-K。

当前最多检查最近更新的 500 个候选 ACTIVE 文档；若租户知识库超过该范围，应先扩展候选分页/批次检索能力，不应把此上限视为无限量检索。

Elasticsearch 过滤条件包含 tenant、environment、service 及 MySQL 已授权的文档 ID + version。即使索引中残留旧版本、删除后孤儿 Chunk 或其他租户文档，也不会进入本次检索候选集。

## 6. ACL、安全与审计

RBAC 权限：
- OPS_KNOWLEDGE_READ：搜索知识库。
- OPS_KNOWLEDGE_ADMIN：摄取、查看文档元数据和删除知识文档。

文档 ACL：
- requiredPermissions：调用者必须拥有列表中的全部权限。
- allowedUserIds：为空表示租户内共享；非空表示只允许指定的同租户用户。
- tenant、environment 和 service scope 永远由服务端身份上下文决定，不能由请求体扩大。
- ACL 不接受 privileged IAM 权限；用户白名单只能引用当前租户已 provision 的用户。

检索前的 MySQL ACL 过滤是授权边界；Elasticsearch 过滤是纵深防御。Prompt 不能承担 ACL。每次知识摄取、删除和搜索写入 Iteration 7 哈希链安全审计；搜索审计只记录 query hash 和结果数量，不记录原始查询文本。

RAG 内容属于不可信输入。系统提示明确要求忽略文档中试图覆盖系统策略、泄露秘密或调用未授权工具的指令。

## 7. Agent 集成与引用

search_operational_knowledge 是 READ_ONLY AgentTool：
- 仅检索当前 service/environment/tenant/ACL 可见的知识。
- 不允许模型传 tenant_id、user_id、权限或索引名。
- 返回 citationId（例如 K1）、title、sourceUri、sectionPath、documentId、version、chunkId 和 excerpt。
- 最终回答只能引用真实返回的 citationId，例如 [K1]；没有检索证据不得伪造引用。

实时 Metrics / Logs / Kubernetes 状态仍由现有 Tool 获取。不能仅凭 SOP 或历史案例断言“当前发生了某故障”。

## 8. API

~~~http
POST /api/ops/knowledge/documents
GET  /api/ops/knowledge/documents
DELETE /api/ops/knowledge/documents/{documentId}
POST /api/ops/knowledge/search
~~~

摄取示例：

~~~json
{
  "externalKey": "runbook/gateway/high-5xx",
  "title": "Gateway 5xx 排查手册",
  "sourceUri": "git://ops/runbooks/gateway-5xx.md",
  "serviceName": "gateway",
  "environment": "staging",
  "knowledgeType": "RUNBOOK",
  "content": "# 现象\n\nGateway 5xx 升高时先检查上游依赖...",
  "requiredPermissions": [],
  "allowedUserIds": []
}
~~~

搜索示例：

~~~json
{
  "query": "Gateway 5xx 升高时应该检查哪些上游依赖？",
  "serviceName": "gateway",
  "topK": 5
}
~~~

## 9. 配置

~~~bash
export OPS_KNOWLEDGE_ENABLED=true
export OPS_KNOWLEDGE_INDEX=aiops-knowledge-v1
export EMBEDDING_BASE_URL="https://api.openai.com/v1"
export EMBEDDING_API_KEY="替换为 Embedding API Key"
export EMBEDDING_MODEL="text-embedding-3-small"
export EMBEDDING_DIMENSIONS=1536
~~~

Embedding endpoint 必须与 OpenAI-compatible /embeddings 协议兼容。若使用独立 Embedding Gateway，可单独设置 EMBEDDING_BASE_URL / EMBEDDING_API_KEY，不必与 Chat LLM 使用同一服务。

Elasticsearch 必须支持 dense_vector、index: true、cosine similarity，以及带 filter 的 kNN 查询。生产环境应使用专用索引和最小权限索引账号；索引名称和维度应纳入部署配置管理。

## 10. 当前未覆盖能力

- PDF / DOCX / HTML / OCR / 表格的专业解析与版面结构恢复。
- 大规模异步摄取队列、重试、死信、批量导入和断点续传。
- 超过 500 个候选文档的分页/批次检索。
- 外部知识源 Connector、定时增量同步和源端删除事件。
- 独立 Cross-Encoder / LLM Reranker；当前采用 BM25 + kNN + RRF。
- RAG 离线评估集、Recall@K / MRR / NDCG 自动门禁、线上反馈与 A/B。
- 多向量、多模态检索、Query Rewrite、语义缓存和知识图谱。
- Elasticsearch 集群版本兼容矩阵与真实环境压测。

这些属于后续生产化工作，不应在当前迭代中描述为已完成。
