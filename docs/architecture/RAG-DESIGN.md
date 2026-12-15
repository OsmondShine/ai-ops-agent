# AI Ops Agent — 企业级 RAG 设计

> 状态：规划中。  
> 主文档：[AI Ops Agent 架构主文档](./AI-OPS-AGENT-ARCHITECTURE.md)。

## 1. RAG 在 AI Ops 中的定位

RAG 用于补充系统的静态和历史知识，不替代实时运维工具。

| 信息类型 | 获取方式 | 示例 |
|---|---|---|
| 实时指标 | Tool Calling | QPS、错误率、P95、JVM 指标 |
| 实时日志 | Tool Calling | 错误堆栈、异常模式 |
| 集群状态 | Tool Calling | Pod、Events、部署状态 |
| 运维知识 | RAG | SOP、排障手册、告警说明 |
| 历史经验 | RAG | 历史故障复盘、根因、修复验证 |
| 系统知识 | RAG | 服务拓扑、依赖关系、容量基线 |

## 2. 数据接入流程

~~~text
Source Connectors
  → Document Parsing
  → Normalize / Clean
  → Chunking
  → Metadata & ACL
  → Embedding
  → VectorStore / Hybrid Index
  → Version / Delete Management
~~~

知识来源可包括 Markdown、PDF、Word、运维手册、SOP、架构文档、历史故障工单和复盘报告。

## 3. Chunk 与 Metadata

Chunk 除文本外，还需保留来源和权限元数据：
- document_id、document_version、chunk_id。
- tenant_id、environment、service_name。
- knowledge_type、severity、system/component。
- source_uri、section_path、updated_at。
- allowed_roles / ACL。
- content_hash、parser_version、embedding_model。

切分策略结合文档结构、标题层级、代码块和表格语义，不宜对所有文档简单固定字符数切割。

## 4. Retrieval 流程

~~~text
User Question
  → Query Rewrite / Intent
  → Tenant + ACL Filter
  → Hybrid Retrieval (keyword + vector)
  → Deduplicate
  → Rerank
  → Freshness / Version Filter
  → Context Assembly
  → LLM
  → citations / source references
~~~

必须先实施权限过滤，再把结果送入模型。Rerank 不能替代 ACL。回答应能引用来源文档、章节或 Chunk。

## 5. 与 Agent Runtime 集成

可将 RAG 暴露为受控能力：
- KnowledgeSearchTool：供 Agent 在需要时查询知识。
- 或在 Runtime 上下文构建阶段执行 Retrieval。
- 检索结果包含来源、版本、权限和置信信息。
- 对故障诊断，可组合“实时证据 + 相关 SOP/历史案例”，顺序由任务策略决定。

RAG 结果同样是非可信内容，不能覆盖系统提示词和工具安全策略。

## 6. 质量与运营

- 离线评估：Recall@K、MRR、NDCG、引用正确率。
- 线上评估：用户反馈、诊断帮助率、人工修正率。
- 数据质量：重复文档、过期文档、缺失 ACL、解析失败。
- 模型/索引升级：记录 parser、embedding、chunking 和 index 版本。
- 删除治理：源文档撤销后，向量索引和缓存同步删除或失效。

## 7. 技术选型原则

Spring AI 可作为 Embedding、VectorStore 和模型调用集成层。具体 VectorStore/搜索引擎需结合现有 Elasticsearch 版本、向量能力、规模、租户过滤和运维成本评估后确定，不在没有压测和版本验证前锁定实现。
