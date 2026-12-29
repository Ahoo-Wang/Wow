---
title: 'wow-view-engine 参考'
description: '@ahoo-wang/wow-view-engine 包的入口、概念、持久化端口与扩展点。'
---

# wow-view-engine 参考

::: info Wow 9.2.0 起在 npm 上
`@ahoo-wang/wow-view-engine` 从 Wow 9.2.0 起在 npm 上，与 Wow 同一个 tag、同一个版本号发布。从 10.0.0 起，只有主版本才会破坏冻结的公开接口面：视图定义、正在使用的宿主导出及其所带出的类型（包括 `ViewStore` 端口）、CSS 合同，以及 `wow-view-engine` 命令（`theme-check --json` 所打印的形状除外）。`/spi`（不含同时从根入口导出的 `MetricFunction` 与 `NewFilter`）、消息键、issue code、图表所画的数据以及其他未冻结的导出均带有 `@experimental`：次版本可能改动或移除它们，并逐条写进发布说明（[兼容规则](../../../typescript/compatibility.md#experimental-declarations)）。模型以[设计文档](https://github.com/Ahoo-Wang/Wow/tree/main/typescript/wow-view-engine/docs/design)为准。宿主常用的符号在下面的[专题页](#topics)里手写说明；每个入口导出的全部名字见生成的[符号索引](/reference/typescript/wow-view-engine/symbols)（英文）。
:::

引擎做什么，见[视图引擎指南](../../../typescript/view-engine/index.md)；从零接入一个业务对象的可运行五步走读，见 [Storybook 接入导览](/storybook/?path=/docs/view-engine-接入导览--docs)。

## 入口

| 入口 | 导出 |
|---|---|
| `@ahoo-wang/wow-view-engine` | 模型类型、纯内核（`validate*`、`compile*`、`project*`）、运行时、`ViewStore` 端口、`MemoryViewStore`、`localStorageSnapshot` |
| `/react` | `useCreateViewEngine`、`useEngine`、`useOpenView`、`useViewRuntime`、`useViewList`、`useViewManager`、`useWorkbench`、`useLeaveGuard`、`useFilterEditor`、`useRecordTable`、`useAnalysisEditor`、`useAnalysisResult`、`useDashboard`、`useSaveCommands`、`useRecordActions`、`RecordActionSlots` |
| `/react/surface-host` | `ViewSurfaceHostContext`、`SurfaceScope`、`useSurfaceHost`、`useRegisterMountedSurface`、`useRegisterMountedActionController` 及相关类型；与 `/react` 和 `/ui` 共享的零引擎 React 入口 |
| `/spi` | 面向 `@ahoo-wang/wow-ai-tools` 等配套包的 `@experimental` 内核、筛选、操作与账本原语（[`/spi` 符号索引](/reference/typescript/wow-view-engine/symbols-spi)，英文） |
| `/ui` | 完整 UI 汇总入口：工作台（`DataWorkbench`、`DashboardWorkbench`、`DatasetWorkbench`）、嵌入（`EmbeddedView`、`EmbeddedDashboard`、`QuickTable`、`QuickAnalysis`）、宿主接线（`ViewHost`、`createWowViewApp`、`bind`、`useViewNavigation`、`useColorMode`）、视图管理（`ViewHeader`、`SaveActions`、`ViewManager`、`LeaveDialog`）、编辑与结果（`FilterPanel`、`RecordTable`、`RecordCards`、`RecordKanban`、`RecordPagination`、`AnalysisTable`、`AnalysisChart`、`DashboardGrid`）、内容面板以及 `MessagesProvider` |
| `/ui/embed` | 轻量嵌入子入口（`QuickTable`、`QuickAnalysis`、`EmbeddedView`、表格、卡片、图表、`FilterPanel`、`MessagesProvider`），不引入仪表盘网格或拖拽依赖 |
| `/ui/workbench` | 数据与数据集工作台子入口（`createWowViewApp`、`DataWorkbench`、`DatasetWorkbench`、`DatasetPlaza`、`RecordKanban`、`ViewHost`、`bind`、`useViewNavigation`、`useColorMode`） |
| `/ui/dashboard` | 仪表盘子入口（`DashboardWorkbench`、`EmbeddedDashboard`、`DashboardGrid`、`useDashboardExtensions`、内容面板） |
| `/testing` | 给宿主的测试：`memorySource` 与 `matches`（带 Wow 查询语义的内存 `ViewSource`）、`resolveNavigation`、`admit`、`actionHarness` |
| `/react-router` | `useReactRouter`：把 React Router 作为路由端口交给宿主的 `ViewHost` |
| `/styles.css` | 完整工作台与仪表盘主题。需要显式导入；任何 JavaScript 入口都不导入 CSS |
| `/embed.css` | 与 `/ui/embed` 配套的轻量样式表（不含工作台与仪表盘外壳样式） |
| `/themes.css` | 可选的预设，由 `data-fve-preset` 选中 |
| `/themes/<名>.css` | 单独一套可选的预设 |
| `/shadcn-bridge.css` | 可选：把宿主的 shadcn token 读进视图的变量，`input`、`ring`、状态色与图表色除外 |

根入口不依赖 React 或 DOM。`react` 和 `react-dom` 是可选的 peer 依赖，只有 `/react` 和 `/ui` 需要；`@base-ui/react`、`lucide-react` 和 `react-error-boundary` 是可选的 peer 依赖，只有 `/ui` 需要（只用根入口或 `/react` 的宿主无需安装，使用 `/ui` 的宿主可与自身依赖共用同一份实例）；`react-router` 只有 `/react-router` 需要，`mingo` 只有 `/testing` 需要，同样是可选的 peer。UI 其余直接依赖（`@tanstack/react-virtual`、`react-day-picker`、`react-grid-layout`、`react-markdown`）仍把 React 列为必需的 peer，所以会自动安装 peer 的包管理器即使只给根入口的宿主也会装上 React，不自动安装的则警告缺少它；根入口从不加载它。包带一个命令 `wow-view-engine theme-check`，按登记表检查宿主的主题（[检查主题](../../../typescript/view-engine/theming.md#检查一套主题)）。

## 概念

每个类型做什么、住在哪里——代码、数据、存储还是内存——以及系统、共享与个人视图、revision 与冲突，见[视图引擎的核心概念](../../../typescript/view-engine/index.md)。

内置字段类型：`string`、`number`、`boolean`、`date`、`datetime`、`enum`、`reference`、`array`、`elementMatch`、`search`，以及由 Wow 元数据过滤支撑的 `documentId`、`aggregateId`、`tenantId`、`ownerId`、`spaceId` 和 `deletion`。

## 持久化 {#persistence}

`ViewStore` 是后端唯一需要满足的端口：

```ts
interface ViewStore {
  list(definitionId: string, options?: ViewListOptions): Promise<ViewListPage>;
  get(id: string, options?: ReadOptions): Promise<ViewInstance>;
  create(input: Omit<ViewInstance, 'id' | 'revision'>, options: WriteOptions): Promise<ViewInstance>;
  save(id: string, config: ViewConfig, revision: string, options: WriteOptions): Promise<ViewInstance>;
  rename(id: string, title: string, revision: string, options: WriteOptions): Promise<ViewInstance>;
  delete(id: string, revision: string, options: WriteOptions): Promise<void>;
  // 可选：没有它，视图管理器就没有「设为共享」「设为个人」。
  changeAudience?(id: string, audience: ViewAudience, revision: string, options: WriteOptions): Promise<ViewInstance>;
  getPreferences(definitionId: string, options?: ReadOptions): Promise<ViewPreferences>;
  setPreferences(definitionId: string, preferences: ViewPreferences, options: WriteOptions): Promise<ViewPreferences>;
  permissions?(definitionId: string): ViewPermissions;
  // 只存在本浏览器里的存储设它：引擎随后不共享其中任何视图。
  readonly local?: boolean;
}
```

| 规则 | 行为 |
|---|---|
| 乐观 revision | 写操作携带期望的 `revision`；不一致时抛出 code 为 `CONFLICT` 的 `ViewStoreError`，界面提供重新加载、覆盖或另存为 |
| 幂等 `requestId` | 每次逻辑写入在 `WriteOptions` 中有一个 `requestId`；超时后重试沿用同一个值，由服务端去重 |
| 权限 | `permissions` 只决定按钮是否可用。授权、可见性过滤和去重都是服务端的职责 |
| 改受众 | `changeAudience` 就地把保存的视图在个人与共享之间移动，id 不变，同样守上面两条规则。要改成视图已有的受众时原样答回；共享仪表盘显示着的视图不能改成个人（`INVALID`，`boards` 是那几块仪表盘的标题） |

每个方法的要点、`ViewStoreError` 的六个代码、`ViewPermissions` 与 `editSystem`，见[持久化端口](./store)。

`MemoryViewStore` 用于测试、示例和只读查询场景。Wow 服务端用 `@ahoo-wang/wow-view-store` 的 [`WowViewStore`](../wow-view-store/)，对接视图存储服务端；只有不是 Wow 的后端才自己实现这个端口。

## 分层

```mermaid
flowchart LR
    Model["model"] --> Filter["filter"]
    Filter --> Record["record"]
    Filter --> Analysis["analysis"]
    Filter --> Dashboard["dashboard"]
    Record --> Runtime["runtime"]
    Analysis --> Runtime
    Dashboard --> Runtime
    Runtime --> ReactEntry["react"]
    ReactEntry --> UIEntry["ui"]
    Store["store"] --> Model
```

架构测试强制以下依赖规则：`model` 不导入任何模块；`filter` 只导入 `model`；`record`、`analysis`、`dashboard` 只导入 `model` 和 `filter`；`runtime` 从不导入 `react` 或 `ui`；`store` 只导入 `model`；`react` 从不导入 `ui`。只使用 `wow-client` 中未弃用的 `FilterExpression` API。

## 扩展点

| 方向 | 机制 |
|---|---|
| 字段类型 | 注册一个 `FieldKind`：操作符、校验、`compile` 到 `FilterExpression`，以及指定某个内置取值输入的编辑器描述 |
| 数据源 | `resources` 的每一项把一份定义与它的数据源（一个 `wow-client` 查询客户端）配成对 |
| 持久化 | Wow 服务端用 `WowViewStore`；别的后端实现 `ViewStore` |
| 操作 | 用 `actions()` 声明并绑到定义上（`bind(id, { actions })`）：放在哪、确认、执行与汇报由引擎负责；`slots`（`global`、`bulk`、`row` 三个渲染函数）是逃生口。它们是代码，从不保存 |
| 外观 | CSS 变量、预设与 shadcn 桥接（见[视图引擎的主题](../../../typescript/view-engine/theming.md)）；通过组合 `/react` Hook 替换组件 |
| 文案 | `en`（英文）与 `zhCN` 两套文案，通过 `messages` 属性或 `MessagesProvider` 合并 |

## 专题 {#topics}

| 专题 | 内容 |
|---|---|
| [引擎与资源](./engine) | `ViewEngine`、它的选项与 `resources`、`ViewSource`、`RuntimeEnvironment` |
| [定义与字段类型](./definitions) | `defineView` 与它的规格、`rowFields`、`text` 键、`FieldKind` 与登记表 |
| [宿主接线](./host) | `ViewHost`、`bind`、路由端口与 `useReactRouter`、声明的操作 `actions()`、`MessagesProvider` 与措辞 |
| [工作台与嵌入](./components) | `DataWorkbench`、`DashboardWorkbench`、`EmbeddedView`、`EmbeddedDashboard` 的属性 |
| [React Hooks](./react) | `/react` 的 Hooks |
| [持久化端口](./store) | `ViewStore`、`ViewStoreError` 的代码、`ViewPermissions`、`MemoryViewStore`、`localStorageSnapshot` |
| [测试工具](./testing) | `/testing` 的 `admit`、`actionHarness`、`memorySource`、`resolveNavigation`，以及端口一致性测试 |
| [Issue code](./issues) | 引擎能报的每个 code 与它的缺省措辞，由公开面清单生成 |
| [符号索引](/reference/typescript/wow-view-engine/symbols)（英文） | 每个入口导出的全部名字、种类与 TSDoc 首句，由构建出的声明生成 |

## 源码

[typescript/wow-view-engine](https://github.com/Ahoo-Wang/Wow/tree/main/typescript/wow-view-engine) · [README](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-view-engine/README.zh-CN.md) · [设计文档](https://github.com/Ahoo-Wang/Wow/tree/main/typescript/wow-view-engine/docs/design) · [Storybook](/storybook/?path=/docs/view-engine-首页--docs)
