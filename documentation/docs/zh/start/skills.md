---
title: Agent Skills
description: 安装七个 Wow 10 Agent Skills，让 AI 编程与运维 Agent 交付经过验证的 Kotlin 服务、TypeScript 客户端、视图、运维 Runbook 与只读业务数据答案。
---

# Agent Skills

通用编程 Agent 经常会臆测过时的 Wow 9.x API、编造不存在的配置项，或给出手写事务外箱、直接改库等反模式建议。Wow 官方提供 **七个专业 Agent Skills**，为你的 AI 编程与运维 Agent 注入 Wow 10 的工作流、架构不变量、授权边界与验证清单——且每个 API 与默认值都会对照你项目实际使用的 Wow 版本核实。

::: tip Agent Skills 与 `@ahoo-wang/wow-ai-tools` 的区别
- **Agent Skills（本页）** 面向*开发者与 SRE 使用的编程/运维 Agent*（如 Claude Code 或 IDE Agent），指导它们开发、迁移、运维与查询 Wow 10 应用。
- **[`@ahoo-wang/wow-ai-tools`](../typescript/ai-tools)** 是运行时 TypeScript 库，用于在你的业务应用或 MCP Server 中直接嵌入*面向终端用户的 AI 助手*。
:::

## 安装 {#install}

全部七个 Skill 打包在 `ahoo-wow-skills` 插件中，同时也随源码发布在仓库的 [`skills/`](https://github.com/Ahoo-Wang/Wow/tree/main/skills) 目录。

**方式一：通过 Ahoo Skills Hub 安装插件**

使用所用 Agent 的插件管理命令安装 `ahoo-wow-skills`（Wow 9.x 应用请安装 `v9` 分支插件；本插件仅面向 Wow 10）。

**方式二：按精确版本 tag 复制到项目的 Skills 目录**

```bash
git clone --depth 1 --branch v10.0.0-rc.35 https://github.com/Ahoo-Wang/Wow.git /tmp/wow-skills
mkdir -p .claude/skills
for skill in wow-develop wow-operate wow-client wow-data-query wow-view-definition wow-view-host wow-migrate; do
  cp -R "/tmp/wow-skills/skills/$skill" ".claude/skills/$skill"
  rm -rf ".claude/skills/$skill/evals"
done
```

每个 Skill 都在各自目录内完全自包含（`SKILL.md`、`agents/`、`references/`，以及可选的 `assets/` 或 `scripts/`；可按所用 Agent 放入 `.claude/skills/` 或 `.agents/skills/`）。升级 Wow 版本后，记得同步刷新插件或从新 tag 重新复制，以获取最新校验与修复。

## 你可以这样提问 {#what-you-can-ask}

安装完成后，直接用自然语言提出需求，Agent 会自动匹配对应 Skill 并完成验证：

- **开发新功能（`wow-develop`）：** *“给 `Account` 新增一条 `FreezeAccount` 命令，重复冻结返回 `409 already-frozen`，冻结后禁止取款，并补齐 `aggregateSpec` 测试。”*
- **生产排障（`wow-operate`）：** *“订单 `SO-261031-42` 在 `OrderSummaryProjection` 上停放了，请先做只读诊断并给出安全重试步骤。”*
- **查询实时业务数据（`wow-data-query`）：** *“上周各仓库延迟发货的订单有多少？给出实际执行的只读查询及注意事项。”*

## 按交付物选择 {#pick-by-deliverable}

| 你的目标 | Skill | 交付物 | 留给其他 Skill |
| --- | --- | --- | --- |
| 开发、审查或诊断 Wow 10 Kotlin 服务（聚合、拒绝、Saga、投影、查询、测试、Spring Boot 宿主） | `wow-develop` | 经验证的代码与测试、审查结论或根因诊断（仅在授权后修改代码） | 9.x 迁移（`wow-migrate`）、生产运维（`wow-operate`）、TypeScript |
| 部署、运维、升级、重建、扩缩容或排查线上服务与集群（停放聚合、订阅、快照、存储、告警） | `wow-operate` | 只读排障报告或带校验步骤的 Runbook；变更操作仅在授权后执行 | 领域代码（`wow-develop`）、9.x 迁移（`wow-migrate`）、业务问答（`wow-data-query`） |
| 编写调用 Wow 服务的 TypeScript 代码（Manifest 生成客户端、`WaitPlan` 流、查询、React Hooks、CoSec） | `wow-client` | 生成或手写的客户端代码，以及 CI 自动校验 | 服务端代码、视图引擎定义与宿主、9.x 客户端迁移 |
| 基于运行中服务的实时数据回答业务问题 | `wow-data-query` | 直接结论、实际执行的只读查询与口径说明 | 客户端代码（`wow-client`）、查询报错排障（`wow-develop`） |
| 编写视图引擎定义（字段、文案、收窄、系统视图、仪表盘） | `wow-view-definition` | `defineView` 定义、提交的能力描述快照、多语言文案、`admit` 测试 | 宿主接线（`wow-view-host`）、客户端代码 |
| 将视图引擎接入 React 宿主（数据源、数据集、`WowViewStore`、`ViewHost`、路由、记录操作） | `wow-view-host` | 宿主接线代码，配套 `actionHarness`、`resolveNavigation` 与 `admit` 测试 | 视图定义内容（`wow-view-definition`） |
| 将 Wow 9.x 服务迁移到 Wow 10（Kotlin 源码、配置、HTTP/TS 客户端、数据导入、切换与回退） | `wow-migrate` | 改写后的源码与 `migration-map.json`、演练与切换证据、回退方案 | 新项目采用（`wow-develop`）、10.x 内部升级 |

## 每个 Skill 内置的安全护栏 {#guardrails-built-into-every-skill}

- **精准触发，不干扰其他项目：** 仅在使用或引入 Wow（`me.ahoo.wow` / `wow-*` / `@ahoo-wang/wow-*`）的仓库或任务中激活，不会误介入普通的 DDD 或 Spring 项目。
- **严格的权限边界：** 代码审查与故障诊断默认只读，未经授权绝不改动代码或线上状态。迁移场景下，改写源码、导入数据与生产切换分为三项独立授权，互不隐含。
- **以证据为准，拒绝臆测：** 当数据库、日志或集群环境不可达时，Skill 会明确标出缺失的证据，而不是假定一切正常。

若发现 Skill 内容有误或该触发时未触发，请先更新插件，再[提交 Issue](https://github.com/Ahoo-Wang/Wow/issues/new?template=skill.md)，标题格式为 `[Skill] <名称>: <问题摘要>`（请勿附带私有业务代码或数据）。
