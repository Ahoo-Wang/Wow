---
title: 视图引擎的核心概念
description: 视图引擎为 Wow 前端消除哪些重复页面、L1/L2/L3 渐进接入阶梯、三条设计事实，以及它的核心组成部分。
---

# 视图引擎的核心概念

业务应用里的大多数页面其实是同一种页面：带筛选、排序和分页的列表，有时配一张图，有时拼成一块数字仪表盘。传统做法为每个业务对象复制一份页面，“加一个筛选条件”“按仓库拆开看看”这类需求每次都要改代码发版。其实数据没有变，变的只是观察它的方式。

`@ahoo-wang/wow-view-engine` 把这件事变成配置。应用声明**数据能怎样被观察**（或在运行时自动发现已发布的数据集），读者在界面上自由决定**这次怎么看**：条件、列、维度与指标、图表与仪表盘。引擎将选择编译成 Wow 查询、渲染结果，并把有价值的视图保存下来。

| 面向 | 收获什么 |
| --- | --- |
| 读者 | 在服务允许的范围内自由筛选、排序、分组和画图；保存、分享并随时复现视图 |
| 开发者 | 最快 5 行代码嵌入数据集表格或图表；或每个业务对象只写一份定义与一个数据源，取代手写列表页、分析页与概览页 |
| 产品 | 一种新的看数视角变成一个保存的视图，不再需要改代码发版 |

它不是数据库、权限系统，也不是通用低代码页面搭建器。数据内容、可筛选/可聚合的能力，以及谁能看哪些行与列，始终由背后的 Wow 服务裁决。

## 渐进式接入阶梯：L1 → L2 → L3 {#progressive-adoption-l1-l2-l3}

不必在第一天就手写完整的 `ViewEngine`、`ViewStore` 和自定义定义，按页面需要选择接入档位即可：

| 档位 | 适用场景 | 写什么代码 |
| --- | --- | --- |
| **L1 — 快速嵌入** | 在任意 React 业务页中直接嵌入已发布数据集的交互式表格或图表（零 `ViewStore`、零 `instanceId`） | 从 `/ui/embed` 引入 `<QuickTable />` 或 `<QuickAnalysis />` + `embed.css` |
| **L2 — 一站式视图应用** | 搭建多数据集探索器或工作台，自动发现 `/wow/dataset` 并自动探测远程/本地视图存储 | 从 `/ui/workbench` 调用 `createWowViewApp({ fetcher, datasets: true, store: { kind: 'auto', ... } })` + `<ViewHost app={app} />` |
| **L3 — 完整领域工作台** | 围绕聚合打造深度定制工作台：提交描述符快照、多语言词表、`admit()` 测试、声明式记录命令（`actions`）与自定义详情抽屉 | `defineView()` + `ViewEngine` + `bind()` + `actions()` + `WowViewStore` |

### L1：5 行嵌入一个数据集 {#l1-embed-a-dataset-in-5-lines}

`<QuickTable />` 与 `<QuickAnalysis />`（位于 `@ahoo-wang/wow-view-engine/ui/embed`，搭配轻量的 `embed.css`，不引入仪表盘网格或拖拽依赖）会自动拉取数据集路径与能力描述符、折叠技术列、合成默认视图，并完整保留排序、筛选、搜索、导出与异常边界状态：

```tsx
import { Fetcher } from '@ahoo-wang/fetcher';
import {
  QuickAnalysis,
  QuickTable,
  zhCN,
} from '@ahoo-wang/wow-view-engine/ui/embed';
import '@ahoo-wang/wow-view-engine/embed.css';

const fetcher = new Fetcher({ baseURL: '/api' });

export function SalesSection({ customerId }: { customerId: string }) {
  return (
    <div style={{ display: 'grid', gap: 16 }}>
      <div style={{ height: 360 }}>
        <QuickAnalysis
          fetcher={fetcher}
          dataset="eshop-ordering.sales"
          scopeFilter={{ customerId }}
          interaction="interactive"
          size="fill"
          locale="zh-CN"
          messages={zhCN}
        />
      </div>
      <div style={{ height: 480 }}>
        <QuickTable
          fetcher={fetcher}
          dataset="eshop-ordering.sales"
          scopeFilter={{ customerId }}
          interaction="interactive"
          size="fill"
          locale="zh-CN"
          messages={zhCN}
        />
      </div>
    </div>
  );
}
```

### L2：一次调用装配完整工作台 {#l2-full-workbench-with-one-factory-call}

`createWowViewApp` 用一次声明式调用取代手动拼接 `ViewEngine`、`DatasetClient`、`DatasetResources` 与 `ViewStore`。配置 `store: { kind: 'auto', ... }` 后，它会自动探测 `GET /view-store/capabilities`，在未部署视图存储服务时优雅降级到浏览器本地存储：

```tsx
import { Fetcher } from '@ahoo-wang/fetcher';
import {
  createWowViewApp,
  DatasetWorkbench,
  ViewHost,
  zhCN,
} from '@ahoo-wang/wow-view-engine/ui/workbench';
import { useDatasets } from '@ahoo-wang/wow-view-engine/react';
import { WowDatasetWordings, WowViewStore } from '@ahoo-wang/wow-view-store';
import '@ahoo-wang/wow-view-engine/styles.css';

const fetcher = new Fetcher({ baseURL: '/api', timeout: 30_000 });

export const app = createWowViewApp({
  fetcher,
  datasets: {
    wordings: new WowDatasetWordings({ fetcher }),
  },
  store: {
    kind: 'auto',
    remote: new WowViewStore({ fetcher }),
    fallback: 'local',
  },
});
void app.ready();

export function SalesExplorer() {
  const datasets = useDatasets(app.datasets!);
  return (
    <ViewHost app={app} locale="zh-CN" messages={zhCN} tokenSource="auto">
      <DatasetWorkbench datasets={datasets} datasetId="eshop-ordering.sales" />
    </ViewHost>
  );
}
```

当需要为记录行声明领域命令、提交聚合描述符快照或编写多语言精调定义时，直接升级到 **L3**（[定义视图](./definitions)、[接入宿主](./host)、[操作](./actions)）。

## 三条事实 {#three-facts}

设计立足于三条事实，其余机制都由此推出：

| 事实 | 推论 |
| --- | --- |
| **定义是代码（或实时数据集描述符）** | 精调定义随应用发布并由 `admit()` 校验；运行时数据集根据实时描述符动态合成定义。保存的视图每次打开都会对照当前定义检查。 |
| **配置是数据** | 保存的视图是纯 JSON：只记录读者的意图，不包含编译后的值或组件名。持久化的只有保存的视图和用户偏好，带乐观 revision 和幂等请求 ID。 |
| **运行时状态是临时的** | 草稿、查询结果、页码与勾选都只存在于打开着的视图实例中，从不持久化。重新打开视图即从头运行。 |

```mermaid
flowchart LR
    Definition["定义<br>代码或实时数据集"] --> Engine["ViewEngine"]
    Store["ViewStore<br>保存的视图、偏好"] --> Engine
    Source["ViewSource<br>Wow 查询路由"] --> Engine
    Engine --> Runtime["打开的视图<br>草稿、结果、选中项"]
    Runtime --> UI["快速嵌入、工作台，<br>或自定义界面"]
```

## 组成部分 {#the-parts}

| 部分 | 是什么 | 位于 |
| --- | --- | --- |
| 定义（`ViewDefinition`） | 一份数据**能**怎样观察：字段、措辞、操作符、记录与分析能力，以及随它发布的系统视图 | 代码（或 `DatasetResources`） |
| 数据源（`ViewSource`） | 数据定义的行从哪里来：一个 Wow 查询路由，经生成的查询客户端或 `DatasetClient` 访问 | 代码 |
| 视图配置（`ViewConfig`） | 一种观察方式**具体**怎样：记录视图、分析视图或仪表盘 | 数据 |
| 保存的视图（`ViewInstance`） | 带 ID、标题、可见范围和 revision 的配置 | 存储 |
| 偏好（`ViewPreferences`） | 一个读者在一份定义上的习惯：视图顺序、默认视图、仪表盘上次打开的标签页 | 存储 |
| 引擎（`ViewEngine`） | 定义、数据源、存储以及已打开视图的注册表；每个应用一个 | 内存 |
| 宿主（`ViewHost`） | 将引擎（或 `WowViewApp`）接入应用路由、语言、主题、命令与 AI 工具登记表的 React 层 | 代码 |

## 定义 {#definitions}

定义的**事实**来自服务：每个 Wow 查询模型都在 `GET /{context}/{aggregate}/{model}/query` 描述自己——路径、值类型、枚举值、时间存储方式和敏感级别。精调定义依据这份描述用 [`defineView`](./definitions) 写成，并与描述快照一同提交。定义在此之上补充**选择**：读者看到哪些字段、按什么顺序、用什么业务措辞、收窄哪些能力。

服务能对字段做什么（不同存储支持的操作符、排序与聚合）随部署环境而变，因此定义不把它写死。运行时引擎通过数据源读取实时描述，只开放当前部署支持的能力。

定义分为两种：

- **数据定义**配对一个数据源，承载一份数据（快照、事件或数据集查询模型）的记录视图和分析视图。
- **仪表盘定义**没有数据源。它是仪表盘所属的目录，面板展示各数据定义的视图。

## 视图 {#views}

视图是观察一份数据定义的一种方式：

| 种类 | 回答什么 | 配置包含 |
| --- | --- | --- |
| 记录视图 | “哪些记录、按什么顺序”：分页或游标列表 | 条件、排序、每页条数、列、汇总，以及表格、卡片或看板布局 |
| 分析视图 | “按什么分组、度量什么”：聚合表格或图表 | 条件、维度、指标、保留分组、排序、前 N 名、表格与图表 |

两者都只发送标准 Wow 查询：记录视图发分页或游标查询，分析视图发聚合查询。配置保存的是**意图**，所以永远不会过时：

```ts
import type { RecordViewConfig } from '@ahoo-wang/wow-view-engine';

export const PAID_THIS_WEEK: RecordViewConfig = {
  kind: 'record',
  filter: {
    op: 'and',
    children: [
      { field: 'state.status', operator: 'in', value: ['PAID'] },
      // “本周”按意图保存，每次运行时动态解析。
      {
        field: 'firstEventTime',
        operator: 'between',
        value: { type: 'preset', preset: 'thisWeek' },
      },
    ],
  },
  filterMode: 'simple',
  refresh: { interval: null },
  sort: [{ field: 'firstEventTime', direction: 'desc' }],
  pageSize: 20,
  summaries: [{ field: 'state.totalAmount', function: 'sum' }],
  layout: 'table',
  table: {
    columns: [
      { field: 'aggregateId' },
      { field: 'state.totalAmount' },
      { field: 'firstEventTime' },
    ],
  },
  card: { title: 'aggregateId', fields: ['state.totalAmount'] },
};
```

- **保存的是配置，不是浏览状态。** 勾选行、当前页码和查询结果从不保存。
- **配置不绑死组件。** 编辑器由字段类型、操作符和值形态推导，升级或更换界面不影响任何已保存视图。
- **配置每次打开都会校验。** 存储里的数据默认不被信任：引用了已删除字段的视图会进入可修复状态，并精准提示问题所在。

## 仪表盘 {#boards}

仪表盘把多个视图组合在一页的 24 列网格中，支持多标签页。每个面板可以是保存的视图、仪表盘自有的分析，或标题、文本、图片、链接等内容面板。仪表盘筛选可跨定义生效：日期筛选通过各面板对应定义的时间字段联动，也可以设置读者不可修改的固定范围。

保存的视图或仪表盘还可以**嵌入**业务页面，不带外部工作台框架（例如在客户详情页展示该客户的订单）。嵌入模式只读不写，见[嵌入](./host#embeds)。

## 谁能看到视图 {#who-sees-a-view}

每个保存的视图都归属一个可见范围：

| 范围 | 由谁维护 | 谁能看到 | 普通读者可执行的操作 |
| --- | --- | --- | --- |
| `system` | 开发者或平台管理员 | 该定义的全部读者 | 打开、设为默认、另存副本；不能直接修改 |
| `shared` | 拥有共享权限的读者 | 该定义的全部读者 | 按宿主权限决定；始终可另存副本 |
| `personal` | 任意读者 | 仅本人 | 全部操作 |

系统视图有三个来源：定义代码内置、视图存储服务配置，以及存储在服务中的系统视图（具备 `editSystem` 权限的人无需发版即可发布）。存储在服务中的系统视图对所有租户全局可见，因此系统仪表盘只能引用系统视图。详情见[保存的视图](./storage)。

## revision 与冲突 {#revisions-and-conflicts}

多人或多标签页同时编辑同一视图是常态，引擎不依赖悲观锁：

- **乐观 revision。** 每个保存的视图携带不透明 revision，每次写入必须声明期望版本；发生并发冲突时由读者决定采用最新版本、强制覆盖或另存副本。
- **幂等请求 ID。** 一次逻辑写入对应一个请求 ID；超时重试复用该 ID，不会重复创建视图。
- **结果未知独立处理。** 未收到应答的写入既不当作成功也不当作失败，解决之前草稿完整保留，避免盲目重发。

## 接下来读什么 {#where-to-go-next}

| 目标 | 阅读 |
| --- | --- |
| 依据查询模型描述编写精调视图定义 | [定义视图](./definitions) |
| 将引擎接入应用：`createWowViewApp`、`ViewHost`、路由、嵌入、词表与测试 | [接入宿主](./host) |
| 在记录行上声明领域命令 | [操作](./actions) |
| 将视图持久化到 `platform/view-store` | [保存的视图](./storage) |
| 将应用内 AI 助手连接到已挂载视图 | [AI 工具](../ai-tools) |
| 预设主题、品牌色或桥接 shadcn 主题 | [主题](./theming) |
| 键盘操作、读屏支持与 WCAG 2.2 合规 | [可访问性](./accessibility) |
| 在严格内容安全策略下运行 | [内容安全策略](./csp) |
| 给业务与分析人员的工作台使用指南 | [工作台](../../data/workbench) |
| 查阅完整类型签名 | [wow-view-engine 参考](../../reference/typescript/wow-view-engine/) |

每个界面的每种状态都可在 [Storybook](/storybook/) 中基于内存数据直接体验。
