# **AI 智能运维 Agent：项目上下文恢复与架构续接**

我已经理解并接续这条技术路线。后续我们不再从 RAG、Agent、Function Calling 的基础知识开始，而是直接进入**企业级 Agent Runtime 的工程设计、代码实现、架构演进和生产落地**。

我会继续以 AI 技术架构师、Java 首席架构师和 AI Agent 系统设计顾问的角色参与这个项目。

## **一、恢复的项目背景**

## **AI 智能运维 Agent**

已有第一版实现

**项目目标**

构建一套基于 Java 的企业级 AI 智能运维系统，实现自然语言运维任务理解、监控数据查询、日志分析、故障诊断、工具执行和诊断报告生成。

**确定的技术栈**

| 技术    | 选型                  |
| ----- | ------------------- |
| 开发语言  | Java 21             |
| 应用框架  | Spring Boot 4.2.0   |
| AI 框架 | Spring AI 2.1.0     |
| 监控    | Prometheus          |
| 日志    | Elasticsearch / ELK |
| 容器编排  | Kubernetes          |
| 知识增强  | RAG                 |
| 推理引擎  | LLM                 |

**核心架构原则**

- Spring AI 提供模型交互和 AI 基础能力。
- 自建 Agent Runtime 管理任务执行生命周期。
- Java 掌握工具执行、权限、状态、事务和安全控制。
- RAG 负责静态知识和历史经验检索。
- 实时运维数据通过 Tools 获取。
- 生产变更必须经过权限校验、人工审批和审计。

## **二、我对当前架构的定位**

我们最终要构建的不是一个简单的 `ChatClient + ToolCallback` 应用，而是一套具有独立执行能力的 Agent Runtime。

建议将整体系统划分为以下层次：

**接入层（API / Web / Chat）**

用户请求、身份认证、会话管理

**Agent Runtime（核心执行引擎）**

Agent Executor · Planner · Context · State Machine

任务调度 · 执行预算 · 状态恢复 · 多轮推理

**模型交互层**

Spring AI

ChatClient / Advisors

Tool Calling

**工具执行层**

Tool Registry

Tool Executor

Permission / Approval

**基础设施与数据层**

Prometheus · Elasticsearch · Kubernetes · RAG · Database · Redis

横向治理能力：认证授权、任务持久化、审计、可观测性、限流、超时、重试和人工审批。

这里有一个重要的架构判断：

**Agent Runtime 应当成为独立的应用核心，而不是 Spring AI 的附属组件。**

未来即使替换模型供应商、调整 Spring AI 版本，或者接入 MCP、多 Agent 协作，也不应该导致核心任务执行机制大规模重构。

## **三、第一版代码仓库：已有实现与架构现状**

我已经查看了你提供的 GitHub 仓库：

[ai-ops-agent — GitHub 项目地址](https://github.com/OsmondShine/ai-ops-agent?utm_source=chatgpt.com)

仓库 README 给出了第一版的模块结构、执行链路、配置方式和后续规划。结合之前的架构讨论，可以恢复出以下实际进度。

### **1. 第一版已经实现的功能**

已实现

| 模块                    | 当前实现                     |
| --------------------- | ------------------------ |
| AgentExecutor         | 使用 ChatClient 组织诊断任务     |
| ToolRegistry          | 注册、发现 AgentTool          |
| ToolExecutor          | 统一工具执行入口                 |
| OpsAiTools            | Spring AI `@Tool` Facade |
| PrometheusMetricsTool | 固定指标模板查询                 |
| ElasticsearchLogsTool | Elasticsearch 日志检索       |
| KubernetesPodsTool    | Pods、Events 只读查询         |
| Security              | 权限与风险等级检查                |
| Timeout               | 有界线程池和执行超时               |
| Audit                 | 已有执行审计日志机制               |

目前的调用链路是：

```
AgentController
    |
    v
AgentExecutor
    |
    v
Spring AI ChatClient
    |
    v
Tool Calling
    |
    v
OpsAiTools (@Tool)
    |
    v
ToolExecutor
    |
    +---- ToolRegistry
    +---- Permission Check
    +---- Risk Check
    +---- Timeout
    +---- Audit
    |
    v
AgentTool.execute()
    |
    +---- Prometheus
    +---- Elasticsearch
    +---- Kubernetes
    |
    v
Tool Result
    |
    v
Spring AI 返回工具结果给 LLM
    |
    v
Final Diagnosis
```

### **2. 当前版本的主要架构缺口**

这里需要特别关注：第一版已经解决了工具调用和基础安全控制问题，但还没有解决 Agent 作为一个长期运行任务的生命周期管理问题。

| 能力      | 当前状态 | 后续目标                       |
| ------- | ---- | -------------------------- |
| 工具注册与执行 | 已实现  | 增强版本和生命周期管理                |
| 多轮推理    | 已实现  | 支持可控执行循环                   |
| 任务持久化   | 未实现  | MySQL                      |
| 任务状态机   | 未实现  | 完整状态转换                     |
| Resume  | 未实现  | 中断后恢复                      |
| Cancel  | 未实现  | 协作式取消                      |
| 幂等执行    | 未完善  | Tool Call 幂等控制             |
| 分布式调度   | 未实现  | MQ + Worker                |
| 人工审批    | 未实现  | 审批工作流                      |
| RAG     | 未实现  | 企业知识检索                     |
| 可观测性    | 基础日志 | Micrometer + OpenTelemetry |

以上状态以仓库 README 所描述的第一版能力为依据，并不代表我已经逐行审计了仓库中的所有 Java 实现。

[image](https://www.google.com/s2/favicons?domain=https://github.com\&sz=32)

OsmondShine/ai-ops-agent: AI智能运维诊断系统 · GitHub



### **3. 已恢复的之前架构决策**

还有几项之前讨论过的决定需要保留：

- 第一版先实现可运行的 Maven Agent Runtime。
- 通过 `LlmClient` 隔离模型供应商。
- 服务端强制执行租户、用户、服务范围和权限校验。
- Prometheus 使用固定 PromQL 模板，不开放任意 PromQL。
- Elasticsearch 不开放任意 SQL 或任意查询能力。
- Kubernetes 第一阶段仅允许只读 API。
- MySQL 负责任务持久化。
- Redis 用于分布式锁和缓存。
- MQ 用于异步任务调度。
- 只读诊断可以自动执行，生产变更必须经过审批。

这些是后续架构演进的基础，不应随意推翻。

## **四、接下来应该优先解决什么？**

我的架构判断是：

**下一阶段不要急着增加更多 Tool，也不要立即进入多 Agent。应该先把第一版升级为具备持久化、可恢复、可中断能力的 Agent Runtime。**

原因很简单：

目前的系统能够完成：

```
用户提问
  → LLM 推理
  → 调用工具
  → 获取数据
  → LLM 分析
  → 返回结果
```

但企业级运维系统还必须能够处理：

```
用户提交任务
  → 创建任务
  → 分配 Worker
  → 开始执行
  → 调用工具
  → 持久化每一步结果
  → Worker 异常退出
  → 任务恢复
  → 继续执行
  → 完成诊断
```

例如：

用户提交：

> 分析 gateway 最近半小时的错误率和延迟是否异常，结合日志与 Pod 状态分析可能原因。

假设执行过程中已经完成：

1. Prometheus 查询错误率。
2. Prometheus 查询 P99 延迟。
3. Elasticsearch 查询错误日志。
4. Worker 在调用 Kubernetes 前发生故障。

如果没有持久化执行状态，系统可能需要重新执行整个任务。

如果具备持久化状态机，系统就可以从最后一个可靠检查点恢复，而不必重新执行所有步骤。

这就是从 Agent Demo 走向企业级 Agent Runtime 的关键区别。

## **五、下一阶段：Agent Runtime 2.0 架构设计**

我建议将下一阶段定义为：

**Agent Runtime 2.0**

下一阶段

**核心目标：从同步 Agent 调用升级为可持久化、可恢复、可调度的任务执行引擎。**

需要完成五项核心能力：

1. Agent 生命周期管理。
2. 任务状态机与状态持久化。
3. 可控 Tool Calling 执行循环。
4. Resume / Cancel / Retry。
5. Worker 调度与分布式执行。

### **1. 建议的工程模块结构**

在现有目录基础上逐步演进，不建议一次性大规模重构。

```
com.example.aiops
│
├── agent
│   ├── AgentExecutor
│   ├── AgentDefinition
│   ├── AgentRequest
│   └── AgentResult
│
├── runtime
│   ├── AgentRuntime
│   ├── AgentRunManager
│   ├── AgentExecutionEngine
│   ├── AgentExecutionContext
│   ├── AgentExecutionPolicy
│   └── AgentExecutionResult
│
├── state
│   ├── AgentState
│   ├── AgentStatus
│   ├── AgentStep
│   ├── StepStatus
│   ├── StateTransition
│   └── AgentStateMachine
│
├── llm
│   ├── LlmClient
│   ├── SpringAiLlmClient
│   ├── LlmRequest
│   └── LlmResponse
│
├── tool
│   ├── AgentTool
│   ├── ToolRegistry
│   ├── ToolExecutor
│   ├── ToolDefinition
│   ├── ToolCall
│   ├── ToolResult
│   └── impl
│
├── security
│   ├── ToolPermissionEvaluator
│   ├── ToolRiskEvaluator
│   ├── ApprovalService
│   └── AuditService
│
├── persistence
│   ├── AgentRunRepository
│   ├── AgentStepRepository
│   ├── AgentMessageRepository
│   └── AgentEventRepository
│
├── scheduler
│   ├── AgentTaskScheduler
│   ├── AgentWorker
│   └── TaskLeaseManager
│
└── springai
    ├── SpringAiConfiguration
    ├── SpringAiToolAdapter
    └── OpsAiTools
```

这里有一个值得注意的设计：

不要让 `AgentExecutor` 同时负责任务调度、状态机、LLM 交互、工具执行和数据库持久化。

建议建立以下依赖关系：

```
AgentController
      |
      v
AgentRunManager
      |
      +---- AgentRunRepository
      |
      v
AgentTaskScheduler
      |
      v
AgentWorker
      |
      v
AgentExecutionEngine
      |
      +---- AgentStateMachine
      |
      +---- LlmClient
      |
      +---- ToolExecutor
      |
      +---- AgentStepRepository
      |
      +---- AgentMessageRepository
```

`AgentExecutionEngine` 只负责单次任务执行过程中的推理与决策，不负责管理任务如何被分配到 Worker。

`AgentRunManager` 负责任务创建、查询、取消、恢复等生命周期操作。

这样可以避免 Runtime 最终演变成一个几千行代码的超级 Executor。

### **2. Agent 任务状态机**

这是下一阶段最重要的基础设施。

建议先定义以下状态：

| 状态               | 含义     |
| ---------------- | ------ |
| PENDING          | 任务已创建  |
| QUEUED           | 等待调度   |
| RUNNING          | 正在执行   |
| WAITING_APPROVAL | 等待人工审批 |
| RETRY_WAIT       | 等待重试   |
| SUCCEEDED        | 执行成功   |
| FAILED           | 执行失败   |
| CANCEL_REQUESTED | 已请求取消  |
| CANCELLED        | 已取消    |
| TIMED_OUT        | 执行超时   |

状态流转：

\#chatgpt-mermaid-\_r_19q\_{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:16px;fill:rgb(13, 13, 13);}@keyframes edge-animation-frame{from{stroke-dashoffset:0;}}@keyframes dash{to{stroke-dashoffset:0;}}#chatgpt-mermaid-\_r_19q\_ .edge-animation-slow{stroke-dasharray:9,5!important;stroke-dashoffset:900;animation:dash 50s linear infinite;stroke-linecap:round;}#chatgpt-mermaid-\_r_19q\_ .edge-animation-fast{stroke-dasharray:9,5!important;stroke-dashoffset:900;animation:dash 20s linear infinite;stroke-linecap:round;}#chatgpt-mermaid-\_r_19q\_ .error-icon{fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_19q\_ .error-text{fill:rgb(13, 13, 13);stroke:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_19q\_ .edge-thickness-normal{stroke-width:1px;}#chatgpt-mermaid-\_r_19q\_ .edge-thickness-thick{stroke-width:3.5px;}#chatgpt-mermaid-\_r_19q\_ .edge-pattern-solid{stroke-dasharray:0;}#chatgpt-mermaid-\_r_19q\_ .edge-thickness-invisible{stroke-width:0;fill:none;}#chatgpt-mermaid-\_r_19q\_ .edge-pattern-dashed{stroke-dasharray:3;}#chatgpt-mermaid-\_r_19q\_ .edge-pattern-dotted{stroke-dasharray:2;}#chatgpt-mermaid-\_r_19q\_ .marker{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_19q\_ .marker.cross{stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_19q\_ svg{font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";font-size:16px;}#chatgpt-mermaid-\_r_19q\_ p{margin:0;}#chatgpt-mermaid-\_r_19q\_ defs [id$="-barbEnd"]{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_19q\_ g.stateGroup text{fill:rgb(83, 154, 248);stroke:none;font-size:10px;}#chatgpt-mermaid-\_r_19q\_ g.stateGroup text{fill:rgb(13, 13, 13);stroke:none;font-size:10px;}#chatgpt-mermaid-\_r_19q\_ g.stateGroup .state-title{font-weight:bolder;fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_19q\_ g.stateGroup rect{fill:rgb(222, 234, 251);stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_19q\_ g.stateGroup line{stroke:rgb(143, 143, 143);stroke-width:1;}#chatgpt-mermaid-\_r_19q\_ .transition{stroke:rgb(143, 143, 143);stroke-width:1;fill:none;}#chatgpt-mermaid-\_r_19q\_ .stateGroup .composit{fill:transparent;border-bottom:1px;}#chatgpt-mermaid-\_r_19q\_ .stateGroup .alt-composit{fill:#e0e0e0;border-bottom:1px;}#chatgpt-mermaid-\_r_19q\_ .state-note{stroke:rgb(107, 198, 127);fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_19q\_ .state-note text{fill:rgb(13, 13, 13);stroke:none;font-size:10px;}#chatgpt-mermaid-\_r_19q\_ .stateLabel .box{stroke:none;stroke-width:0;fill:rgb(222, 234, 251);opacity:0.5;}#chatgpt-mermaid-\_r_19q\_ .edgeLabel .label rect{fill:rgb(222, 234, 251);opacity:0.5;}#chatgpt-mermaid-\_r_19q\_ .edgeLabel{background-color:rgb(252, 252, 252);text-align:center;}#chatgpt-mermaid-\_r_19q\_ .edgeLabel p{background-color:rgb(252, 252, 252);}#chatgpt-mermaid-\_r_19q\_ .edgeLabel rect{opacity:0.5;background-color:rgb(252, 252, 252);fill:rgb(252, 252, 252);}#chatgpt-mermaid-\_r_19q\_ .edgeLabel .label text{fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_19q\_ .label div .edgeLabel{color:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_19q\_ .stateLabel text{fill:rgb(13, 13, 13);font-size:10px;font-weight:bold;}#chatgpt-mermaid-\_r_19q\_ .node circle.state-start{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_19q\_ .node .fork-join{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_19q\_ .node circle.state-end{fill:rgb(83, 154, 248);stroke:transparent;stroke-width:1.5;}#chatgpt-mermaid-\_r_19q\_ .end-state-inner{fill:transparent;stroke-width:1.5;}#chatgpt-mermaid-\_r_19q\_ .node rect{fill:rgb(222, 234, 251);stroke:rgb(83, 154, 248);stroke-width:1px;}#chatgpt-mermaid-\_r_19q\_ .node polygon{fill:rgb(222, 234, 251);stroke:rgb(83, 154, 248);stroke-width:1px;}#chatgpt-mermaid-\_r_19q\_ [id$="-barbEnd"]{fill:rgb(143, 143, 143);}#chatgpt-mermaid-\_r_19q\_ .statediagram-cluster rect{fill:rgb(222, 234, 251);stroke:rgb(83, 154, 248);stroke-width:1px;}#chatgpt-mermaid-\_r_19q\_ .cluster-label,#chatgpt-mermaid-\_r_19q\_ .nodeLabel{color:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_19q\_ .statediagram-cluster rect.outer{rx:5px;ry:5px;}#chatgpt-mermaid-\_r_19q\_ .statediagram-state .divider{stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_19q\_ .statediagram-state .title-state{rx:5px;ry:5px;}#chatgpt-mermaid-\_r_19q\_ .statediagram-cluster.statediagram-cluster .inner{fill:transparent;}#chatgpt-mermaid-\_r_19q\_ .statediagram-cluster.statediagram-cluster-alt .inner{fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_19q\_ .statediagram-cluster .inner{rx:0;ry:0;}#chatgpt-mermaid-\_r_19q\_ .statediagram-state rect.basic{rx:5px;ry:5px;}#chatgpt-mermaid-\_r_19q\_ .statediagram-state rect.divider{stroke-dasharray:10,10;fill:rgb(243, 243, 243);}#chatgpt-mermaid-\_r_19q\_ .note-edge{stroke-dasharray:5;}#chatgpt-mermaid-\_r_19q\_ .statediagram-note rect{fill:rgb(243, 243, 243);stroke:rgb(107, 198, 127);stroke-width:1px;rx:0;ry:0;}#chatgpt-mermaid-\_r_19q\_ .statediagram-note rect{fill:rgb(243, 243, 243);stroke:rgb(107, 198, 127);stroke-width:1px;rx:0;ry:0;}#chatgpt-mermaid-\_r_19q\_ .statediagram-note text{fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_19q\_ .statediagram-note .nodeLabel{color:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_19q\_ .statediagram .edgeLabel{color:red;}#chatgpt-mermaid-\_r_19q\_ [id$="-dependencyStart"],#chatgpt-mermaid-\_r_19q\_ [id$="-dependencyEnd"]{fill:rgb(143, 143, 143);stroke:rgb(143, 143, 143);stroke-width:1;}#chatgpt-mermaid-\_r_19q\_ .statediagramTitleText{text-anchor:middle;font-size:18px;fill:rgb(13, 13, 13);}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].statediagram-cluster rect{fill:rgb(222, 234, 251);stroke:url(#chatgpt-mermaid-\_r_19q\_-gradient);stroke-width:1;}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].statediagram-cluster rect.outer{rx:5px;ry:5px;filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_19q\_ .node .neo-node{stroke:rgb(83, 154, 248);}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].node rect,#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].cluster rect,#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].node polygon{stroke:url(#chatgpt-mermaid-\_r_19q\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].swimlane.cluster rect{filter:none;}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].node path{stroke:url(#chatgpt-mermaid-\_r_19q\_-gradient);stroke-width:1px;}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].node .outer-path{filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].node .neo-line path{stroke:rgb(83, 154, 248);filter:none;}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].node circle{stroke:url(#chatgpt-mermaid-\_r_19q\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].node circle .state-start{fill:#000000;}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].icon-shape .icon{fill:url(#chatgpt-mermaid-\_r_19q\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_19q\_ [data-look="neo"].icon-shape .icon-neo path{stroke:url(#chatgpt-mermaid-\_r_19q\_-gradient);filter:drop-shadow( 1px 2px 2px rgba(185,185,185,1));}#chatgpt-mermaid-\_r_19q\_ :root{--mermaid-font-family:-apple-system-body,ui-sans-serif,-apple-system,system-ui,"Segoe UI",Helvetica,"Apple Color Emoji",Arial,sans-serif,"Segoe UI Emoji","Segoe UI Symbol";}PENDINGQUEUEDRUNNINGWAITING_APPROVALRETRY_WAITSUCCEEDEDFAILEDCANCEL_REQUESTEDTIMED_OUTCANCELLED下一轮推理审批通过审批拒绝重试

这里有三个设计要求：

**第一，状态只能通过状态机修改。**

不允许在各个业务类中直接随意设置 `AgentStatus`。

例如：

```
public interface AgentStateMachine {

    void transition(
            String runId,
            AgentStatus targetStatus,
            String reason
    );

    boolean canTransition(
            AgentStatus current,
            AgentStatus target
    );
}
```

实际实现还需要保证数据库条件更新与状态转换处于同一事务中，避免并发 Worker 发生非法状态覆盖。

**第二，任务状态和执行步骤状态必须分离。**

一个 Agent Run 可以包含多个 Step：

```
AgentRun
  |
  +---- Step 1: LLM_ANALYSIS
  |
  +---- Step 2: PROMETHEUS_QUERY
  |
  +---- Step 3: PROMETHEUS_QUERY
  |
  +---- Step 4: ELASTICSEARCH_QUERY
  |
  +---- Step 5: KUBERNETES_QUERY
  |
  +---- Step 6: FINAL_DIAGNOSIS
```

Run 描述整个任务的生命周期，Step 描述任务内部的执行过程。

**第三，任务状态必须能够反映真实执行情况。**

不能仅仅因为 Java 方法返回了异常，就直接认定任务失败。例如 Worker 失联时，可能有一个 Tool 已经执行完成，只是执行结果还没有写入数据库。这类情况需要通过执行记录、租约和恢复策略处理。

### **3. 核心数据模型**

我建议首先建立四张核心表。

| 表               | 职责                         |
| --------------- | -------------------------- |
| `agent_run`     | 任务基本信息和当前状态                |
| `agent_step`    | 每轮推理及工具执行记录                |
| `agent_message` | LLM 对话消息和 Tool Call/Result |
| `agent_event`   | 任务状态变化及审计事件                |

核心关系：

```
agent_run
    |
    +---- agent_step
    |          |
    |          +---- agent_message
    |
    +---- agent_event
```

`agent_run` 建议包含：

```
CREATE TABLE agent_run (
    id              BIGINT PRIMARY KEY AUTO_INCREMENT,
    run_id          VARCHAR(64) NOT NULL,
    tenant_id       VARCHAR(64) NOT NULL,
    user_id         VARCHAR(64) NOT NULL,

    agent_code      VARCHAR(128) NOT NULL,
    task_description TEXT,

    status          VARCHAR(32) NOT NULL,

    current_step    INT DEFAULT 0,
    max_steps       INT DEFAULT 20,

    total_tokens    BIGINT DEFAULT 0,
    total_tool_calls INT DEFAULT 0,

    cancel_requested TINYINT DEFAULT 0,

    version         BIGINT DEFAULT 0,

    created_at      DATETIME(3) NOT NULL,
    started_at      DATETIME(3),
    finished_at     DATETIME(3),
    updated_at      DATETIME(3) NOT NULL,

    UNIQUE KEY uk_run_id (run_id),
    KEY idx_tenant_status (tenant_id, status),
    KEY idx_status_created (status, created_at)
);
```

几个关键设计：

- `run_id`：对外使用的任务唯一标识。
- `tenant_id`：多租户隔离。
- `version`：乐观锁控制并发状态更新。
- `current_step`：记录当前执行进度。
- `cancel_requested`：支持协作式取消。
- `max_steps`：控制任务最大执行步骤。

生产环境还需要增加任务租约字段，例如 `lease_owner`、`lease_until` 和 `fencing_token`，用于避免旧 Worker 在租约过期后继续写入执行结果。

此外，`agent_message` 不能简单只保存用户问题和最终答案，还必须保存模型的 Tool Call 请求、工具返回结果以及对应的调用 ID，否则无法可靠地恢复 LLM 对话上下文。

## **六、一个重要的架构决策：是否继续使用 Spring AI 自动 Tool Calling？**

这里我想特别展开，因为它会直接影响 Runtime 2.0 的架构。

第一版使用：

```
chatClient.prompt()
    .tools(opsAiTools)
    .call()
    .content();
```

这没有问题。

Spring AI 的 `ToolCallingAdvisor` 会自动管理：

1. 模型请求。
2. Tool Call 识别。
3. Tool 执行。
4. Tool Result 回填。
5. 下一轮模型请求。
6. 最终结果返回。

但是对于需要任务持久化和断点恢复的 Runtime，我们需要更细粒度的执行控制。

Spring AI 2.x 提供了三种工具调用控制方式：

| 方式                   | 特点                 |
| -------------------- | ------------------ |
| Framework-Controlled | 框架管理完整工具调用循环       |
| Advisor-Controlled   | 通过自定义 Advisor 扩展循环 |
| User-Controlled      | 应用自行管理每一轮工具调用      |

官方文档也明确支持关闭 `ToolCallingAdvisor` 自动注册，让应用自己驱动工具执行循环。

[image](https://www.google.com/s2/favicons?domain=https://docs.spring.io\&sz=32)

Home+2





我的推荐

&#x20;对于 Runtime 2.0，采用 **User-Controlled Tool Execution**。



原因：

- 每轮 LLM 请求都可以持久化。
- 每次 Tool Call 都可以独立记录。
- 工具执行前可以检查取消请求。
- 可以在审批节点暂停。
- 可以控制最大执行轮数和 Token 预算。
- Worker 崩溃后可以从已持久化的步骤恢复。

但不是说第一版的自动循环设计错误。

它适合 MVP 阶段。现在是随着企业级能力增加，逐步将执行循环的控制权收回 Runtime。

官方文档中的 `AdvisorParams.toolCallingAdvisorAutoRegister(false)` 和 `ToolCallingManager` 正是实现这种模式的关键接口。

[image](https://www.google.com/s2/favicons?domain=https://docs.spring.io\&sz=32)

Home



## **七、Runtime 2.0 的核心执行流程**

建议将执行引擎组织为下面这个流程：

```
AgentWorker
    |
    v
加载 AgentRun
    |
    v
检查任务状态、租约和取消标志
    |
    v
加载 AgentContext
    |
    v
LlmClient.call()
    |
    v
保存 LLM Response
    |
    +---- 没有 Tool Call
    |          |
    |          v
    |      保存最终答案
    |          |
    |          v
    |       SUCCEEDED
    |
    +---- 存在 Tool Call
               |
               v
          检查预算
               |
               v
          检查工具权限
               |
               v
          检查风险等级
               |
               v
          是否需要审批？
               |
         +-----+-----+
         |           |
        是           否
         |           |
         v           v
    WAITING_       ToolExecutor
    APPROVAL          |
         |            v
         |         保存结果
         |            |
         +-----<------+
                      |
                      v
                 更新 Context
                      |
                      v
                 下一轮 LLM
```

特别注意：每次执行都应该有明确的持久化边界。

例如：

```
事务 A：
  保存 LLM 请求和响应
  保存 Tool Call
  创建 Tool Step
  提交

执行 Tool：
  调用 Prometheus API

事务 B：
  保存 Tool Result
  更新 Step 状态
  提交

下一轮：
  根据持久化消息构建 Prompt
  调用 LLM
```

不要把外部 HTTP 请求和整个 Agent 执行循环放进一个数据库事务。

否则长时间执行会导致数据库连接占用、事务过长以及锁竞争。

另外，外部工具执行和数据库提交无法组成普通的分布式原子事务。即使使用幂等键，也必须考虑执行成功但结果提交失败的情况。第一阶段只读工具可以安全重试查询；将来增加写操作时，必须引入业务幂等键、执行确认和必要的补偿机制。

## **八、建议的实施顺序**

我建议把 Runtime 2.0 拆成以下迭代。

1. **Iteration 1：任务持久化**

   优先实施
    - AgentRun / AgentStep / AgentMessage。
    - MySQL Repository。
    - Agent 状态机。
    - 每轮 LLM 和 Tool 调用持久化。
2. **Iteration 2：可控执行引擎**
    - Spring AI User-Controlled Tool Calling。
    - AgentExecutionEngine。
    - 最大执行轮数。
    - Token / Tool Budget。
    - 执行超时与异常处理。
3. **Iteration 3：任务生命周期**
    - Resume。
    - Cancel。
    - Retry。
    - Worker 崩溃恢复。
    - 任务租约与幂等。
4. **Iteration 4：分布式执行**
    - MQ 任务调度。
    - Agent Worker。
    - Redis 分布式协调。
    - 死信队列。
    - 任务调度监控。
5. **Iteration 5：企业级安全治理**
    - 人工审批。
    - 工具风险等级。
    - 执行审计。
    - 多租户隔离。
    - OpenTelemetry。

## **九、我们接下来具体从哪里开始？**

我的建议是先不要直接写 MQ 和 Redis 代码。

先完成一个真正重要的架构改造：

**把当前第一版的 AgentExecutor 拆分为 AgentRunManager + AgentExecutionEngine + AgentStateMachine，并完成 MySQL 持久化。**

这个阶段完成后，我们就拥有了一个能够独立管理任务生命周期的 Agent Runtime 核心。

然后再把 Spring AI 的自动工具循环改造为可控工具调用循环。

后续讨论我会遵循以下几个原则：

- 以现有 `ai-ops-agent` 仓库为演进基础，而不是重新创建 Demo。
- 保留已经实现的 Prometheus、Elasticsearch、Kubernetes 工具。
- 尽可能兼容现有 ToolRegistry、ToolExecutor 和 OpsAiTools。
- 每次架构改造都明确涉及的类、接口、调用链和数据库变更。
- 区分第一阶段必须实现的能力和未来可以扩展的能力。

**下一步建议：从&#x20;**`AgentRun / AgentStep / AgentMessage`**&#x20;的领域模型、MySQL 表结构、Repository 接口以及 AgentStateMachine 的完整 Java 21 实现开始。**

这样我们可以真正进入 Runtime 2.0 的代码级架构设计，而不是停留在概念讨论层面。

后续如果需要逐文件审查和修改 GitHub 仓库中的实际代码，可以进一步连接 GitHub，以便围绕真实代码进行迭代。