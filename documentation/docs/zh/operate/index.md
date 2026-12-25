---
title: 运行 Wow
description: Wow 服务从零到生产上线的运维总览——Wow 省去了哪些基础设施复杂度、完整运维导航图与上线前检查清单。
---

# 运行 Wow

Wow 服务是一个可单节点或多节点运行的 Spring Boot 应用。同一服务的各节点共享同一个数据库（PostgreSQL 或 MongoDB），通过数据库租约自动发现彼此并划分日志分区，通过私有内部端口互通；不同服务之间经由 Kafka 协作。

## 生产环境里你不再需要运维的东西

Wow 直接消除了传统事件驱动架构中最沉重的几类基础设施负担：

- **无需 ZooKeeper、独立协调集群或 Kafka 消费者组。** 节点借助自身数据库中的轻量租约自组织（每节点约 1.3 次存储操作/秒），扩缩容、滚动升级或节点故障时自动重新平衡分区。
- **无需事务外箱（Outbox）或双写同步链路。** 事件日志是唯一事实来源；快照、Saga、投影、Elasticsearch 检索副本、Kafka 发布流与 ClickHouse 数据集全部从持久化检查点消费日志，且随时可在线重建。
- **单条坏消息不再拖垮整条分区。** 处理器持续失败时，Wow 仅将出错的那一个聚合停放进失败台账（通过 Ops Console 集中处置），同分区的其他聚合照常推进。
- **不再手写易漂移的 Kubernetes 样板。** Gradle 插件直接从编译期 Manifest 产出 Helm values、Kustomize 基础清单与非 root Dockerfile；启动检查对未知 `wow.*` 键与表结构偏差快速失败。

## 从零到生产上线

```mermaid
flowchart TB
    subgraph Provision["搭建与部署"]
        direction LR
        S1["1. 选择存储<br/>PG / Mongo · +ES · +CH"] --> S2["2. 配置服务<br/>wow.* 与 DDL validate"] --> S3["3. 部署上线<br/>Helm / Kustomize / K8s"]
    end
    subgraph Operate["加固与运维"]
        direction LR
        S4["4. 安全加固<br/>CoSec 网关与网络策略"] --> S5["5. 观测与定容<br/>OTel · 探针 · 容量规划"] --> S6["6. 上线后运维<br/>滚动升级 · 备份 · Ops 控制台"]
    end
    Provision --> Operate
```

## 运维导航 {#the-pages}

### 部署与配置

| 页面 | 内容 |
| --- | --- |
| [部署模型](./topology) | 服务与节点、分区租约、公私双端口、启停与优雅关闭、迁移待机模式 |
| [配置服务](./configuration) | 生产最小配置模板、优先级、自动推导值、快速失败的键与名称校验 |
| [Kubernetes](./kubernetes) | 构建生成的 Helm values、`wow-service` Chart、Kustomize、Dockerfile、网络策略、探针与自动扩缩 |
| [Spring Cloud 服务发现](./spring-cloud) | 非 Kubernetes 环境下经 CoSky、Consul、Eureka、Nacos 或 ZooKeeper 发现对等节点 |

### 存储与 Sink

| 页面 | 内容 |
| --- | --- |
| [选择存储](./choosing-storage) | 选型决策树：MongoDB 与 PostgreSQL 对比、Elasticsearch 检索副本、ClickHouse 分析数仓 |
| [PostgreSQL](./postgresql) | 表结构、`wow.ddl` 校验、服务端调优、同步故障切换、连接池 Sizing 与多库拆分 |
| [MongoDB](./mongodb) | 副本集强约束、故障切换、分片集群、集合布局与 `mongo:8.0` 分配器调优 |
| [Kafka](./kafka) | 何时需要 Kafka、主题命名、分区规则、多副本持久性（`RF>=3`）与持久命令摄入 |
| [ClickHouse](./clickhouse) | 数仓 Sink、DDL 与物化视图、集群部署、`wow_catalog` 与数据集查询 |
| [Elasticsearch](./elasticsearch) | 快照检索副本与唯一快照存储对比、全文搜索（`@QueryText`）与事件检索 Sink |

### 安全与控制台

| 页面 | 内容 |
| --- | --- |
| [保护部署](./security) | CoSec 网关模式、调用方认证、命令与读取授权、封闭内部端口、个人数据治理 |
| [ops 服务与控制台](./ops-console) | 跨服务集中失败台账、停放聚合的精准重试/跳过、静态拓扑视图与 Webhook 告警 |
| [数据目录控制台](./analytics-catalog-console) | 审查数仓数据源、治理脱敏与审批流、发布数据集并在行级直接发起业务操作 |

### 上线后运维

| 页面 | 内容 |
| --- | --- |
| [健康、指标与追踪](./observability) | Actuator 就绪/存活探针、致命错误隔离、OTel 追踪与 Micrometer 指标、告警清单 |
| [伸缩与容量](./scaling) | 分区数规划、命令转发、准入与查询舱壁、积压追赶并发上限 |
| [容量规划](./performance) | GCP C3 独立虚拟机实测基线、单命令资源成本、磁盘与 Sink 校准、节点估算公式 |
| [备份与恢复](./backup) | 必须共同备份的核心数据 vs 自动可重建数据、整库恢复标准流程 |
| [重建与重放](./replay) | 读模型在线重建、状态修订自动原地重建快照、访问属性历史回刷 |
| [升级部署](./upgrades) | 相邻 10.x 次版本零停机滚动升级、格式/事件/契约演进护栏 |
| [故障排查](./troubleshooting) | 值班告警分诊速查表、启动拒绝、超时、订阅停放/卡顿与租约存储故障排查 |

## 上线生产之前 {#before-production}

**存储**

- 服务运行在持久化后端上（提供 `DataSource` 或 `MongoClient`），生产节点绝不启用开发 profile（`dev`、`local`）。
- 首次部署前确定 `wow.log.partitions`；日志建好后无法更改分区数。
- 数据库账号权限与 `wow.ddl` 匹配（`auto` 需要建表权限，或提前建好表结构后使用 `validate`）。
- 日志、检查点、租约、失败台账、预留键与定时器作为同一份一致快照联合备份。

**集群与 Kubernetes**

- 同一服务的所有节点保持一致的 `wow.service`、分区数与存储布局。
- 集群内节点互通内部端口，集群外部任何流量不可达内部端口。
- Pod 终止宽限期覆盖 `preStop` + 最长等待 + 节点停止上限（`wow-service` Helm Chart 会自动推导；见[部署模型](./topology#starting-and-stopping)）。
- 就绪与存活探针指向 `/actuator/health/readiness` 与 `/actuator/health/liveness`，生产环境运行在 JDK 25 上（[JDK](./kubernetes#the-jdk)）。

**服务之间**

- 服务拥有的每个 Kafka 主题均已预先创建并满足持久性要求（`RF>=3`、`min.insync.replicas>=2`）；命令主题分区数与 `wow.log.partitions` 严格一致（[Kafka](./kafka#topics)）。
- 每个服务明确配置内部端口上信任的对等服务及允许调用的命令。

**安全**

- 逐项核对[保护部署检查清单](./security#checklist)。

**运维**

- 已部署 ops 服务汇聚各服务失败台账，并针对 `wow.subscription.parked.aggregates`、`paused.partitions` 与 `stalled` 配置告警（[ops 服务与控制台](./ops-console)）。
- 所有 `wow.*` 配置项及属于 Wow 分组的 `WOW_…` 环境变量均有效（未知键会在启动期快速失败）。
