---
title: 从这里开始
description: 按角色划分的七条 Wow 文档阅读路径，每条给出最短上手顺序。
---

# 从这里开始

选择与你当前角色匹配的路径。每条路径都按最短上手顺序排列，站点的其余页面可在需要时随时查阅。

## 决定是否使用 Wow {#deciding-whether-to-use-wow}

1. [为什么选择 Wow](./why-wow)：Wow 消除哪些样板代码与分布式风险、实测证据、架构前提，以及适用边界。
2. [快速开始](./quickstart)：两分钟跑起示例银行服务，或从零一步步构建。
3. [架构总览](../concepts/)与[从模型到视图、数据集与 AI](../concepts/views-datasets-ai)：一份领域模型如何同时驱动写入、订阅、查询、视图与 AI。
4. [性能评测](../guide/performance)：GCP C3 独立云主机吞吐、故障切换恢复与 Axon 4 对比数据。
5. [端到端教程](./tutorial)：两个限界上下文协同工作，从购物篮结账一路走到订单支付与 Web 界面。

## 用 Kotlin 构建服务 {#building-a-service-in-kotlin}

1. [快速开始](./quickstart)、[端到端教程](./tutorial)，或[多模块布局与接入已有服务](./existing-project)。
2. [开发指南](../guide/)：聚合与业务拒绝、Saga、投影、查询、归属与访问策略、测试与 Spring Boot 宿主。
3. [Agent Skills](./skills)：借助 `wow-develop` 让编程 Agent 遵循 Wow 10 规范并自动验证改动。

## 用 TypeScript 调用服务与构建界面 {#calling-a-service-building-uis-in-typescript}

1. [TypeScript 概览](../typescript/)：全部六个包的职责，以及它们如何围绕 Manifest 协同工作。
2. [生成客户端](../typescript/generate)、[发送命令](../typescript/commands)与[读取与查询](../typescript/queries)。
3. [视图引擎](../typescript/view-engine/)：开箱即用的表格、分析图表与用户可配置仪表盘。

## 分析数据与搭建仪表盘 {#analyzing-data-building-dashboards}

1. [Wow 系统中的数据](../data/)：统一查询语言下的快照、事件流与 ClickHouse 数据集。
2. [分析查询](../data/querying)，再查阅[查询语言参考](../reference/query-language)。
3. [数据集与分析目录](../data/datasets)、[Wow Insights](../data/insights) 与[数据工作台](../data/workbench)。

## 接入 AI 助手与编程 Agent {#integrating-ai-assistants-coding-agents}

1. [AI 工具](../typescript/ai-tools)：在 MCP Server、CLI Agent 或前端应用中集成 `@ahoo-wang/wow-ai-tools`，获得能力描述校验、审批门禁与幂等写恢复。
2. [用 Agent 查数据](../data/agents)：用 `wow-data-query` 安全回答实时只读业务问题。
3. [Agent Skills](./skills)：安装全部七个 Skill，用于 AI 辅助开发、运维、前端集成与迁移。

## 在生产环境中运行 Wow {#running-wow-in-production}

1. [运行 Wow](../operate/)：生产部署组成与存储选型。
2. [部署模型](../operate/topology)、[配置服务](../operate/configuration)与 [Kubernetes](../operate/kubernetes)。
3. [健康、指标与追踪](../operate/observability)、[故障排查](../operate/troubleshooting)与[ops 服务与控制台](../operate/ops-console)。

## 从 9.x 迁移 {#moving-from-9-x}

1. [从 9.x 迁移](../migrate/)：架构变化与端到端迁移路径。
2. [V10 中的 9.x 能力](../migrate/capabilities)，再读[迁移源码](../migrate/source)。
3. [迁移数据](../migrate/data)与[切换上线](../migrate/cutover)。

如果想为 Wow 框架本身做贡献，请从[代码库导览](../contribute/)开始。
