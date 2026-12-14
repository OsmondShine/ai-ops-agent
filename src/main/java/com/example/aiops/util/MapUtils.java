package com.example.aiops.util;

import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class MapUtils {
    private MapUtils() { }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) return (Map<String, Object>) map;
        return Collections.emptyMap();
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object value) {
        if (value instanceof List<?> list) return (List<Object>) list;
        return List.of();
    }


    public static void main(String[] args) {
        String src = "已完成诊断，事实收集充分。以下是结论。\n\n---\n\n## 一、故障摘要\n\n过去 30 分钟，`ticket-order` 服务访问日志仅收到 **2 次请求**，全部命中 `/api/order/condition`，**错误率 100%**（样本量极小，仅 2 笔）：\n\n| 时间 (UTC) | 状态码 | 耗时 | traceId | 结果 |\n|---|---|---|---|---|\n| 11:18:45 | 411 | 19ms | e3d0272ee7134d48 | 业务码：请至少输入一个查询条件（参数校验拦截） |\n| 11:25:10 | 502 | 6840ms | 031b403798834513 | 全表查询触发 `Java heap space` → 服务端错误 |\n\n与此同时，监控与日志显示服务在 11:18–11:20 期间经历了一次**带端口冲突的异常重启**，重启后堆内存上限被从 512MB 下调到 256MB，随后在 11:25 的请求上发生**堆内存耗尽（OOM）**。\n\n---\n\n## 二、关键证据（观测事实）\n\n1. **接口错误画像**（Elasticsearch 聚合）：`/api/order/condition` 共 2 次调用，错误 2 次，其中 1 个 5xx（502）；502 那笔 avg/max 耗时达 3429/6840ms。\n2. **应用日志**：\n   - 11:18:25 与 11:19:20 两次出现 `APPLICATION FAILED TO START`，根因 `Caused by: java.net.BindException: Address already in use`——**Tomcat 28080 端口被占用**，实例反复启动失败。\n   - 11:25:10 出现 `TransientDataAccessResourceException: java.sql.SQLException: Java heap space`，对应 SQL：\n     `SELECT ... FROM t_order a WHERE stock_source != 'NEW'`（**无 LIMIT、无绑定参数**），执行时堆内存打满。\n3. **JVM 日志**：11:18:45 有 `业务异常: 请至少输入一个查询条件`（对应 411）；11:19:46 `{dataSource-1} closed`（旧实例释放连接/关闭）。\n4. **监控指标（Prometheus）**：\n   - `jvmHeapMaxBytes` 在 ~11:20:32 从 **536870912（512MB）→ 268435456（256MB）**，`jvmHeapUsedBytes` 同期从 ~288MB 骤降至 ~31MB——强烈说明**发生了一次更换堆配置的进程重启**。\n   - 11:25:32–11:29 出现明显 GC 压力：`jvmGcPauseRate` 峰值 2.2%、`jvmGcMaxPauseSeconds` 最高 **594ms**、`jvmGcPromotedBytesPerSec` ~986KB/s，与 OOM 查询时间吻合。\n   - P95 延迟在 11:21–11:24 出现 ~94ms 的小峰值（对应重启后 JVM 预热/JIT/类加载）。\n\n---\n\n## 三、可能根因（按证据强弱排序）\n\n**1. [证据强] `/api/order/condition` 未带查询条件时触发无界全表查询，导致堆内存耗尽**\n- 直接证据：11:25 的 502 请求执行的 SQL 是 `WHERE stock_source != 'NEW'`，既没有订单号/手机号/收货人/买家昵称等过滤，也没有 LIMIT/分页，`traceId` 与应用日志中 `Java heap space` 异常一一对应。\n- 影响：`t_order` 大表全部匹配行被一次性加载进内存，超出堆上限。\n\n**2. [证据强] 重启后 JVM 堆上限减半（512MB→256MB），放大了 OOM 风险**\n- 指标明确显示 11:20:32 前后 `jvmHeapMaxBytes` 减半。OOM 恰好发生在堆上限只有 256MB 的新实例上。\n\n**3. [证据中] 部署/重启期间存在端口冲突（28080 被占用）**\n- 11:18、11:19 两次 `BindException: Address already in use`。疑似滚动发布时新旧实例短暂重叠，或存在重复进程/错误端口配置，需要 Kubernetes 侧确认。\n\n**4. [证据中，需进一步验证] 新版代码可能丢失了“至少一个查询条件”的校验**\n- 11:18:45 的 411 说明旧实例仍会拦截“无查询条件”请求；但同一接口 11:25:10（重启后）却直接执行了无过滤 SQL，说明重启后校验未生效或代码已被改动。这是“为什么会打出全表 SQL”的关键假设，需核对代码版本。\n\n---\n\n## 四、影响范围\n\n- 受影响的端点：`/api/order/condition`（订单条件查询），当前表现为“无查询条件时必现 502/OOM”。  \n- 流量层面影响有限（半小时仅 2 笔，均为本地 `curl` 发起、`clientIp=127.0.0.1`），但**该端点当前功能不可用**，且任何无筛选条件的调用都可能把 256MB 堆打满，存在拖垮整个实例的风险。\n- 服务本身无大面积 5xx（Prometheus `fiveXXRate` 序列显示为 0，但该序列在 11:26 之后才有值，且 502 为单点事件，速率计算未体现，属**证据盲区而非“正常”**）。\n\n---\n\n## 五、建议的下一步排查\n\n1. **确认代码/配置变更**：核对重启前后的发布版本，重点看 `/api/order/condition` 的入参校验是否被移除或绕过，以及堆上限从 512MB 改为 256MB 是否为本次发布引入。\n2. **确认端口冲突来源**：在 Kubernetes（默认 namespace `default`）检查 `ticket-order` 的 Pod 副本数、是否出现双副本抢占同一 hostPort/端口、以及 11:18–11:20 的滚动发布事件（这是只读排查，需用可用的 K8s 只读工具）。\n3. **补齐查询约束**：为 `findByCondition` 强制加上“至少一个条件”校验与 `LIMIT/分页`，并对 `stock_source != 'NEW'` 这类可能全表扫描的查询评估索引与结果集上限。\n4. **验证 OOM 是否可复现**：在可控环境用单笔空条件请求 + 256MB 堆复现，观察 GC 日志与堆转储，确认是结果集过大还是存在一次性加载/连接查询放大问题。\n5. **指标口径核对**：Prometheus `p95Latency` 与 `fiveXXRate` 未反映 6.8s 的 502 单点，建议核对指标采集周期/聚合窗口是否会吞掉低频慢请求。\n\n> 说明：以上均为诊断结论与建议，未执行任何变更。Prometheus 中 `fiveXXRate=0` 与访问日志中 1 个 502 存在口径差异，已作为证据盲区标注，未将缺失数据推断为正常。";
        System.out.println("输出: " + src);
    }
}
