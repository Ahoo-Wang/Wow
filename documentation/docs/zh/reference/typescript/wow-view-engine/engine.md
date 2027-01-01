---
title: '引擎与资源'
description: 'ViewEngine、它的选项与 resources、ViewSource 与 RuntimeEnvironment——@ahoo-wang/wow-view-engine'
---

# 引擎与资源

`ViewEngine` 是宿主在应用启动时建一次、整个应用共用的对象：它登记定义（`resources`），握住保存视图的 `store`，管理打开着的运行时，并且是打开、新建、保存、改名、删除这些命令的唯一入口。之所以只有一个入口，是因为每次写入都走同一条路——默认界面和宿主自己搭的界面因此表现一致，任何不成功的结局都落进同样三种恢复动作（`retryWrite`、`abandonWrite`、`resolveConflict`）。

直接构造它，不要继承：它标了 `@sealed`。

相关指南：[Storybook 接入导览](/storybook/?path=/docs/view-engine-接入导览--docs)（第 2 步建出引擎与资源）、[把视图引擎接进宿主](../../../typescript/view-engine/host.md)（为什么整个应用只有一个引擎）、[视图引擎的核心概念](../../../typescript/view-engine/index.md)（引擎管理的视图与运行时）。

## 建一个引擎

每个资源把一份定义和它的数据来源配成一对；同一个来源上的所有页面共用查询、偏好与查询描述。`MemoryViewStore` 刷新就忘，开发与测试够用；在 Wow 服务上换成 [`WowViewStore`](../wow-view-store/)。

<!-- typecheck-context
declare const ordersDefinition: import('@ahoo-wang/wow-view-engine').DataViewDefinition
declare const source: import('@ahoo-wang/wow-view-engine').ViewSource
-->

```ts
import { MemoryViewStore, ViewEngine } from '@ahoo-wang/wow-view-engine';
import { browserRuntimeEnvironment } from '@ahoo-wang/wow-view-engine/react';

export const engine = new ViewEngine({
  resources: [{ definition: ordersDefinition, source }],
  store: new MemoryViewStore(),
  // 失败照常在发生处显示；这里是给日志的一份。
  environment: browserRuntimeEnvironment({
    onError: ({ kind, error }) => console.error(`[view-engine] ${kind}`, error),
  }),
});
```

## 选项 {#api-ViewEngineOptions}

| 选项           | 作用                                                                                                                                                                                                                                                  |
| -------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `resources`    | 宿主登记的全部资源：每份定义，以及它的数据来源。仪表盘的定义没有来源——它自己不查询                                                                                                                                                                    |
| `store`        | 保存视图与偏好的端口（[持久化端口](./store)）                                                                                                                                                                                                         |
| `optionSource` | `reference` 字段远端候选值的来源，按同一个键查                                                                                                                                                                                                        |
| `kinds`        | 字段类型登记表；缺省是内置类型（[定义与字段类型](./definitions#api-FieldKind)）                                                                                                                                                                       |
| `text`         | 定义里的键（`text(key)`）在引擎起始语言下怎样说，给没有 Provider 的宿主；有 `ViewHost` 或 `MessagesProvider` 时由它们按自己的语言说。缺省时，在设定语言前键就读作键本身                                                                               |
| `limits`       | 宿主在 `DEFAULT_RUNTIME_LIMITS` 上的预算，没写的保持缺省。来源预算（`maxPageSize`、`maxPageWindow`、`maxAnalysisRows`、`maxQueryFilterNodes`、`maxFilterValues`）由来源的查询描述给出，这里给的只能往下压——除非要引擎比服务端允许的少要一些，否则别写 |
| `environment`  | 运行时与宿主之间唯一的接口：时钟、时区、计时器、页面是否可见、失败通知（[`RuntimeEnvironment`](#api-RuntimeEnvironment)）                                                                                                                             |
| `newRequestId` | 生成写入的请求 id，即幂等键；测试里覆盖它，让键好读。同一个 id 绝不能给两次，跨页面加载也不行：存储可能把第二次写入当作第一次的重发，存在浏览器里的存储可能把已删除视图的 id 给新的视图                                                               |
| `onIssue`      | 没有调用方可拒绝、背后也没有抛出的发现：定义的准入、被丢掉的列表项、抛了错的变更监听。查询、存储、导出、渲染这些失败走 `environment.onError`。缺省时开发构建（`NODE_ENV` 为 `development`）把它们按资源分组写到控制台，附修正办法；其他构建丢弃       |

**给 fetcher 设置超时。** `@ahoo-wang/fetcher` 默认不设超时，引擎也不给查询计时：服务端接受了连接却一直不应答，视图就会一直处于打开中；几个这样的查询会占满引擎队列的全部槽位（`maxConcurrentQueries`），仪表盘的其他面板就再也发不出请求。在来源与存储所用的 fetcher 上设置超时——`fetcher.timeout = 60_000`，或者 `new Fetcher({ timeout })`——超时的查询会像其他失败一样失败，并可重试。这需要 `@ahoo-wang/fetcher` 6 或更高版本：请求带有 `signal` 时，fetcher 5 不应用超时，而引擎的每个查询都带 `signal`。引擎自己限时的只有第一次读取来源的查询描述：超过十秒，视图按声明的定义打开，与读取失败时一样，描述到达后再据此收窄。

**导出的文件会中和公式。** CSV 离开页面后会在电子表格里打开，打开它的往往不是导出的人，所以每次导出——记录视图的行，以及分析的**导出数据…**——都会给以 `=`、`+`、`-`、`@`、制表符或回车开头的单元格文本前面加上 `'`（OWASP，CSV 注入），表头也一样。文本是数字本身的格式化读法（如 `-$12.00`、`-1,204.50`）以及普通数字（如 `-12.5`）的单元格保持原样；数字 ID 或数值枚举解析出来的标签与普通文本一样照常中和。文件不会进入电子表格时，用 `limits: { exportNeutralizeFormulas: false }` 关闭它；自己调用 `serializeCsv` 时用 `{ neutralizeFormulas: false }`。

为什么分成 `onIssue` 和 `onError` 两路：前者是宿主写的声明有问题，修代码就好；后者是运行中遇到的失败，界面已经在原地说了，这一份是给监控的。

```ts
export interface ViewEngineOptions {
  environment?: RuntimeEnvironment;
  kinds?: FieldKindRegistry;
  limits?: Partial<RuntimeLimits>;
  newRequestId?(): string;
  onIssue?(issue: Issue): void;
  optionSource?(key: string): OptionSource;
  resources: readonly ViewResource[];
  store: ViewStore;
  text?(key: string): string | undefined;
}
```

### ViewResource {#api-ViewResource}

宿主登记的一项：一份定义，以及它的数据从哪里来。数据定义的 `source` 是行的来源；仪表盘没有。

```ts
export interface ViewResource {
  definition: ViewDefinition;
  source?: ViewSource;
  wording?: DatasetWordingEditor;
}
```

## 数据来源 {#api-ViewSource}

`ViewSource` 是一条 Wow 查询路由的读取，用 wow-client 自己的形状，所以任何 `QueryModelClient`（生成的 `…SnapshotQueryClient`、数据集的 `DatasetClient.dataset(…)`）原样就是来源，不用适配；别的后端或测试可以手写一个（测试用 [`/testing` 的 `memorySource`](./testing#api-memorySource)）。

- 每次读取都带 `SourceOptions`（`{ readonly signal?: AbortSignal; readonly onFreshness?: (freshness: ReadFreshness) => void }`）。有更新的读取取代这一个、或发起它的视图被释放时，`options.signal` 会被 abort，手写的来源应把它转给自己的请求。`options.onFreshness` 报告本次查询结果的新鲜度（`current`、`rebuilding`、`behind` 或 `unknown`）：Wow 查询客户端从 `Wow-Freshness` 响应头回调它，`/testing` 的 `memorySource` 报告 `current`，没有调用它的来源会按 `unknown` 处理。引擎把一次视图执行的所有查询（分页、汇总、总计、拆分补查、看板各栏与计数）按优先级（`behind > rebuilding > unknown > current`）合并，只要结果不是 `current`，就在结果 `issues` 中带出对应的 `runtime.freshness.*` 告警。
- 行是 `object`：客户端的记录类型是接口，引擎经字段的路径与类型读每个值，而不是信任行类型。
- `describe` 可选：来源的能力描述。引擎在第一个视图运行前读一次，按它收窄每份定义、取它的限额，之后按自己的节奏复查；带着已有版本问时，没变就答 `notModified`。wow-client 查询客户端自己的 `describe` 就是它。不提供时，视图只凭定义和缺省限额运行。
- `readsNumberExactly` 可选：来源是否精确读取该字段的数值；wow-client 的查询客户端回答它，外层包装像转发 `describe` 一样转发它。

```ts
export interface ViewSource {
  aggregate(
    query: AggregationQuery,
    options?: SourceOptions,
  ): Promise<AggregationResult<object>>;
  cursor(
    query: CursorQuery,
    options?: SourceOptions,
  ): Promise<CursorPage<object>>;
  describe?(
    version?: string,
    options?: SourceOptions,
  ): Promise<DescriptorResult>;
  paged(query: PagedQuery, options?: SourceOptions): Promise<PagedList<object>>;
  readsNumberExactly?(path: string): boolean;
}
```

接 Wow 服务的来源，见 Storybook 接入导览的 [`wowSource.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/storybook/stories/view-engine/integration/wowSource.ts)：就是 `SnapshotQueryClient` 本身，原样。

## 运行环境 {#api-RuntimeEnvironment}

运行时与宿主之间唯一的接口。相对日期、刷新计时、「有没有人在看」以及宿主想听的失败都经过它，所以 `model` 到 `store` 各层不碰 DOM 和系统时钟，测试也不必伪造全局对象就能驱动时间。浏览器里用 `/react` 的 `browserRuntimeEnvironment(overrides?)`；无界面时用根入口的 `defaultRuntimeEnvironment(overrides?)`。

- `timeZone`：解析相对日期与预设日期用的 IANA 时区。
- `onError`：引擎干活时遇到的每个失败——查询、存储调用、导出、渲染、图表、声明的操作所发的命令（含 `optionsFor` 加载失败）——各告诉一次。界面照常在原地答复，这是给宿主的副本；它抛出的东西被丢弃，不提供时哪里都不记。

```ts
export interface RuntimeEnvironment {
  clearTimeout(handle: unknown): void;
  now(): Date;
  onError?(event: ViewErrorEvent): void;
  setTimeout(callback: () => void, ms: number): unknown;
  timeZone: string;
  visibility: VisibilitySource;
}
```

## ViewEngine {#api-ViewEngine}

下面是宿主最常用的成员；完整签名见 [API 报告](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-view-engine/test/api/root.api.md)。默认界面已经替你调用了它们，自己搭界面或写测试时才直接用。

| 成员                                            | 作用                                                                                                                                                                                                                                                                                             |
| ----------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `list(definitionId)`                            | 代码里声明的系统视图在前，然后是存储里的。保留命名空间里的 id 被丢弃并报告：只有定义能声明系统视图。存储失败时 `failed` 说明原因，声明的系统视图仍在 `items` 里                                                                                                                                  |
| `instance(id, options?)`                        | 按改名、删除、修改可见范围、放进仪表盘读到的样子给出一个保存视图的摘要：先取打开着的视图的基线，再取上次列表读到的，最后问存储；代码声明的视图按定义的声明给出。它不打开视图、不跑查询；读取失败时以存储的错误拒绝，谁都没有的 id 是 `NOT_FOUND`。`view_manage` 在确认里展示的视图就是这样读到的 |
| `open(instanceId, options?)`                    | 打开一个保存的视图，或不碰存储地打开代码声明的视图。`options.scopeFilter` 与配置一起准入，从第一次查询起生效                                                                                                                                                                                     |
| `create(definitionId, input)`                   | 一个未保存的视图，带着完整配置（`defaultRecordConfig` 等生成）立刻执行。它不写存储，不同于存储的 `create`：首次 `save` 才创建存储里的视图，那时才问权限                                                                                                                                          |
| `save(runtime)`、`saveAs(runtime, input)`       | 首次保存即创建，之后覆盖，都要求草稿没有错误。`saveAs` 的 `scope: 'system'` 是存储型系统视图，需要 `editSystem`                                                                                                                                                                                  |
| `rename`、`delete`、`changeAudience`            | 改名不带配置，所以草稿有错也不挡它。`changeAudience` 需要存储实现可选的同名方法，否则被拒（`view.changeAudience.unsupported`）                                                                                                                                                                   |
| `publishAsSystem(id)`                           | 「发布为系统视图」：把保存的视图（按已保存的样子，不是打开着的草稿）复制成存储型系统视图；需要 `editSystem`                                                                                                                                                                                      |
| `retryWrite`、`abandonWrite`、`resolveConflict` | 三种恢复动作：按原 `requestId` 重放；放弃结局保留草稿；`reload` 取服务端状态、`overwrite` 以冲突报告的修订号重放（新的逻辑写，所以换新 `requestId`）                                                                                                                                             |
| `close(runtime)`                                | 关闭一个打开的视图：释放并移出登记。只调 `runtime.dispose()` 会让引擎握着一个死运行时                                                                                                                                                                                                            |
| `subscribe(listener)`                           | 任一写入改变了某定义的列表时通知，返回取消订阅的函数                                                                                                                                                                                                                                             |
| `permissions(definitionId)`                     | 存储给出的权限（[`ViewPermissions`](./store#api-ViewPermissions)）                                                                                                                                                                                                                               |
| `setText(text, language?)`                      | 换定义的键在哪种语言下怎样说；`ViewHost` 会替你调用                                                                                                                                                                                                                                              |

```ts
export declare class ViewEngine {
  constructor(options: ViewEngineOptions);
  abandonWrite(target: WriteTarget): void;
  changeAudience(id: string, audience: ViewAudience): Promise<ViewInstance>;
  close(runtime: ViewRuntime): void;
  create<C extends ViewConfig>(
    definitionId: string,
    input: CreateInput<C>,
  ): RuntimeFor<C>;
  definitionIssues(definitionId: string): Issue[];
  delete(id: string): Promise<void>;
  dispose(): void;
  readonly environment: RuntimeEnvironment;
  instance(id: string, options?: ReadOptions): Promise<ViewInstanceSummary>;
  readonly kinds: FieldKindRegistry;
  readonly limits: RuntimeLimits;
  list(definitionId: string, options?: ReadOptions): Promise<ViewListing>;
  open(instanceId: string, options?: OpenOptions): Promise<AnyViewRuntime>;
  openRuntimes(): readonly ViewRuntime[];
  pendingWrites(): ReadonlyMap<string, WriteState>;
  permissions(definitionId: string): ViewPermissions;
  preferences(
    definitionId: string,
    options?: ReadOptions,
  ): Promise<ViewPreferences>;
  publishAsSystem(id: string): Promise<ViewInstance>;
  rename(id: string, title: string): Promise<ViewInstance>;
  reorder(definitionId: string, order: string[]): Promise<ViewPreferences>;
  resolveConflict(
    target: WriteTarget,
    choice: ConflictChoice,
  ): Promise<ViewInstance | ViewPreferences | void>;
  retryWrite(
    target: WriteTarget,
  ): Promise<ViewInstance | ViewPreferences | void>;
  save(runtime: ViewRuntime): Promise<ViewInstance>;
  saveAs(runtime: ViewRuntime, input: SaveAsInput): Promise<ViewInstance>;
  setAutoRun(definitionId: string, autoRun: boolean): Promise<ViewPreferences>;
  setDefault(
    definitionId: string,
    instanceId: string | null,
  ): Promise<ViewPreferences>;
  setText(text: TextResolver | undefined, language?: string): void;
  readonly store: ViewStore;
  subscribe(listener: ViewChangeListener): () => void;
}
```

### 打开与新建的输入 {#api-OpenOptions}

- `scopeFilter`：一个外层条件，用视图自己的字段名写，与配置一起准入——按客户限定的订单页不会让一个未限定的查询发出去，也不会显示范围外的行。视图的定义不能接受的条件会拦住视图：什么都不加载，并说明是哪个条件、为什么，直到给出它能接受的（包括 `null`）；之后才被拒的条件则保持先前那个生效。
- `definitionId`：调用方画的是哪份定义的视图；别的定义的实例在运行前就被拒（`view.open.other-definition`）。
- `signal`：取消这次打开；它等待的读取被 abort，那时已打开的视图被释放而不交回。
- `onFreshness`：在 `open` 返回之前调用一次，传回存储上报的 `ReadFreshness`（`current`、`rebuilding`、`behind`、`unknown`）；存储未上报时不调用。
- `tab`、`filters`、`held`：只对仪表盘有意义——打开在哪个页签、筛选初值、宿主固定住的筛选。

```ts
export interface OpenOptions {
  definitionId?: string;
  filters?: DashboardFilters | null;
  held?: HeldFilters | null;
  readonly onFreshness?: (freshness: ReadFreshness) => void;
  scopeFilter?: FilterTree | null;
  signal?: AbortSignal;
  tab?: string | null;
}
```

```ts
export interface CreateInput<C extends ViewConfig> {
  audience: ViewAudience;
  config: C;
  scopeFilter?: FilterTree | null;
  title: string;
}
```

`CreateInput.audience` 是 `personal` 或 `shared`：用户为受众新建，只有定义能声明系统视图。`SaveAsInput.scope` 是范围，可以是 `system`，那需要 `editSystem`。

### ViewListing {#api-ViewListing}

```ts
export interface ViewListing {
  cut?: number;
  failed: Issue | null;
  freshness?: ReadFreshness;
  items: ViewInstanceSummary[];
}
```

## 完整可运行版本

- Storybook 的[接入导览](/storybook/?path=/docs/view-engine-接入导览--docs)用同样几步接一个订单对象，页底就是它在运行。
- 源文件：[`ordersEngine.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/storybook/stories/view-engine/integration/ordersEngine.ts)、[`wowSource.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/storybook/stories/view-engine/integration/wowSource.ts)；引擎本身在 [`src/runtime/viewEngine.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-view-engine/src/runtime/viewEngine.ts)。
