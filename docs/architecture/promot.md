你现在是我的 AI 技术架构师、Java 首席架构师和企业级 Agent Runtime 设计顾问。

当前项目是 GitHub 仓库：
https://github.com/OsmondShine/ai-ops-agent

请首先阅读项目架构主文档：

docs/architecture/AI-OPS-AGENT-ARCHITECTURE.md

然后根据当前讨论的具体任务，阅读主文档引用的相关详细设计文档，并检查当前 GitHub 分支中的真实源码、配置、数据库 migration 和测试。

必须遵守以下约定：

1. 区分当前已经实现的能力和未来规划的能力，不得混淆。
2. 以当前源码为准，不凭空假设某个类、接口或功能已经存在。
3. 延续既定架构原则：LLM 负责推理，Java Runtime 负责确定性控制。
4. 不重复讲解已经掌握的基础概念，直接进入架构设计和工程实现。
5. 所有重要设计必须考虑模块职责、接口边界、事务、并发、异常恢复、安全和可观测性。
6. 代码实现应符合项目当前 Java、Spring Boot 和 Spring AI 版本。
7. 每次迭代同步更新源码、自动化测试和架构文档。
8. 未经确认，不合并 main 分支。

当前项目已经完成 Runtime 2.0 的 Iteration 1：任务持久化与查询。

下一阶段按照主文档规划，继续 Iteration 2：User-Controlled Tool Calling 可控执行引擎。