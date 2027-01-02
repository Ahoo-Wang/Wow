---
title: '宿主接线'
description: 'ViewHost、bind、路由端口、声明的操作 actions() 与措辞 MessagesProvider——@ahoo-wang/wow-view-engine'
---

# 宿主接线

宿主在页面外面写一次 `ViewHost`，把几个端口填上：数据（`engine`）、路由（`router`）、主题、语言、每个资源在这个宿主里的行为（`bindings`）。其下的每个界面——工作台、嵌入、仪表盘——只取自己所在处不同的东西：`<DataWorkbench definitionId="orders" />`。路由、国际化与主题仍然归宿主，端口只是通向它们的桥。

相关指南：[把视图引擎接进宿主](../../../typescript/view-engine/host.md)（`ViewHost`、[`bind`](../../../typescript/view-engine/host.md#bind)、[路由端口](../../../typescript/view-engine/host.md#router-port)、[措辞与语言](../../../typescript/view-engine/host.md#messages)）、[声明式操作](../../../typescript/view-engine/actions.md)（怎样[声明一个操作](../../../typescript/view-engine/actions.md#declare)、放在哪、确认与结局）。

## ViewHost {#api-ViewHost}

`ViewHost` 可以嵌套，内层盖在外层之上——一个页面自己的绑定、第二个引擎——而界面自己的 `engine`、`messages`、`locale`、`onNavigate` 或 `record` 仍然优先。只有最外层的宿主去画 `<html>`：明暗模式、预设、品牌色。

<!-- typecheck-context
declare const orderActions: import('@ahoo-wang/wow-view-engine').RecordActions
declare const ORDERS_WORDS: Readonly<Record<string, string>>
-->

```tsx
import { useMemo, type ReactNode } from 'react';
import type { ViewEngine } from '@ahoo-wang/wow-view-engine';
import { bind, ViewHost, zhCN } from '@ahoo-wang/wow-view-engine/ui';
import { useReactRouter } from '@ahoo-wang/wow-view-engine/react-router';
import '@ahoo-wang/wow-view-engine/styles.css';
import '@ahoo-wang/wow-view-engine/themes.css';

const MESSAGES = { ...zhCN, ...ORDERS_WORDS };

// 放在 React Router 的 RouterProvider 里面。
export function AppHost({ engine, children }: { engine: ViewEngine; children: ReactNode }) {
  const router = useReactRouter();
  const bindings = useMemo(
    () => [
      bind('orders', {
        // 去订单的每条路——链接、仪表盘的追问、导航——都走这条路由。
        route: view => (view === null ? '/orders' : `/orders?${new URLSearchParams({ view })}`),
        actions: orderActions,
      }),
    ],
    [],
  );
  return (
    <ViewHost
      engine={engine}
      router={router}
      locale="zh-CN"
      messages={MESSAGES}
      bindings={bindings}
      preset="contrast"
      rememberColorMode="orders-app.color-mode"
    >
      {children}
    </ViewHost>
  );
}
```

| 属性 | 作用 |
|---|---|
| `engine` | 应用的引擎，建一次。没有它的内层宿主用外层的 |
| `bindings` | 每个资源在这个宿主里的行为（`bind`）——路由、记录的读法、记录上的命令；内层宿主按 id 覆盖 |
| `router` | 路由端口：`/react-router` 的 `useReactRouter()`，或在别的路由上写三个成员。有了它引擎管地址：离开仪表盘或视图的每条路都走目标资源的路由；工作台打开地址里的 `?view=` 并写回；绑定资源的记录详情跟随 `?idOf=` 写着自己定义的 `?id=`（没有 `?idOf=` 的只在页面上只有一个定义的工作台时读），工作台经地址换视图时两者一起去掉；交接的视图、仪表盘的筛选与页签作为历史条目的 state 旅行 |
| `boardsInAddress` | 仪表盘的筛选与页签是否也写进地址的查询串（`?boards=`），让链接在同样的筛选上打开仪表盘：当链接发出的日报。缺省关，因为写进查询串的筛选很长；不写时取外层宿主的；没有 `router` 时无效 |
| `characterKeys` | 三个单字符键是否起作用：`/` 把键盘移到视图的搜索框，J 与 K 在记录详情里逐条走，都只在键盘位于视图或详情之内、且不在输入框里时起作用。缺省开；用户用语音下命令、或页面有自己按键的宿主把它们关掉，界面随后既不响应也不宣告它们（WCAG 2.1.4）。不写时取外层宿主的 |
| `navigate` | 每条离开的路交给宿主自己处理，而不是交给路由器：经目标资源的路由解析后交出（`ViewRoute`）；URL 与没有路由的资源原样交出 |
| `locale`、`messages` | 语言端口：值显示用的语言，以及合并在当前生效措辞之上的措辞——引擎自己的和定义的键（`text(key)`）一样。换了它，每个打开的视图重画，不重开、不重查、不变脏 |
| `tokenSource`、`preset`、`brand` | 主题的两条路：`tokenSource="host"` 取宿主自己的变量，即它的 shadcn 主题（宿主导入 `shadcn-bridge.css`），而不是预设；或 `preset` 命名一套预设（导入它的样式表），宿主自己的界面经 `fve-tokens` 穿上它。`brand` 是盖在预设上的品牌色 |
| `colorMode`、`rememberColorMode` | 明暗：缺省 `system`，引擎在 `<html>` 上画 `.dark` 与 `color-scheme` 并实时跟随系统；`light`／`dark` 起始固定；`host` 表示宿主自己画（如 next-themes），引擎只跟随 `.dark`。读者用 `useColorMode` 另选；`rememberColorMode` 是在本机记住这个选择的 `localStorage` 键 |

主题的细节见[视图引擎主题](../../../typescript/view-engine/theming.md)。

```ts
export interface ViewHostProps {
  bindings?: readonly ViewBinding[];
  boardsInAddress?: boolean;
  brand?: string;
  characterKeys?: boolean;
  children: import('react').ReactNode;
  colorMode?: HostColorMode;
  engine?: ViewEngine;
  locale?: string;
  messages?: ViewMessages;
  navigate?(to: ViewDestination): void;
  preset?: ViewPreset;
  rememberColorMode?: string;
  router?: ViewRouter;
  tokenSource?: ViewTokenSource;
}
export declare function ViewHost(input: ViewHostProps): import('react').JSX.Element;
```

## bind {#api-bind}

把一份定义在宿主里的行为绑上：`bind(definitionId, options)`。界面自己的同名属性优先。id 必须是某份资源登记的定义：`ViewHost` 把给它的每个绑定交给引擎核对（`checkBinding`），没登记的 id——拼错的 id，它的路由、读法与操作原本会悄悄丢掉——经 `onIssue` 报 `binding.definition.unknown`，每个 id 一次。它是 warning 而不是 error：绑定会传给内层宿主，所以外层 `ViewHost` 上写给内层嵌套引擎的定义的绑定，会在外层引擎那里被报一次；按功能开关裁掉了资源、却留着它的绑定的，也一样。两者都不坏任何东西：把这样的绑定写到内层宿主上，或者留着、不理这条 warning。

| 选项 | 作用 |
|---|---|
| `route` | 这份定义的视图或仪表盘在宿主地址里的位置：打开 `instanceId` 的页面路径——`null` 表示没人保存过的视图（分组上的追问、仪表盘自己的分析），它在页面的缺省视图上打开并整体交接。引擎把路径连同页面打开所需的东西（`ViewRoute.state`）交给路由器或 `navigate`；没有路由的定义原样交出。`useViewNavigation` 问链接时不带 `target` |
| `actions` | 它的记录能接受的命令，用 [`actions()`](#api-actions) 声明：引擎把它们放到记录出现的每个地方——工作台的行、选择、详情，以及建在它上面的仪表盘记录面板——先问、几条几条地执行、再报告结果 |
| `slots` | 宿主自己的标记，画在声明的操作之后——视图上方一个、选择上一个、每行一个：声明说不了的东西的出口，比如一个外链 |
| `detail` | 一条记录怎样读：详情自己的读法、标题、分节、谁握着打开哪条记录——即 `DataWorkbench` 的 `record.detail`，也是 `EmbeddedView` 的 `detail` 打开时用的 |

```ts
export declare function bind(definitionId: string, options?: ViewBindingOptions): ViewBinding;

export interface ViewBindingOptions {
  actions?: RecordActions;
  detail?: RecordDetailOptions;
  route?(instanceId: string | null, target?: RoutedTarget): string;
  slots?: RecordActionSlots;
}

export interface ViewBinding extends ViewBindingOptions {
  readonly definitionId: string;
}
```

`useViewNavigation()` 列出宿主导航里的位置：每个绑了 `route` 的已登记资源，按登记顺序，带它的系统视图，标题按当前措辞说出；`current` 读路由器的地址，没有路由器时没有当前项。

## 路由端口 {#api-ViewRouter}

`ViewRouter` 是宿主的路由器在引擎眼里的样子，不管用的是哪个库。它的合同在对象的身份上：**`location` 变了就是一个新的 `ViewRouter` 对象，没变就是同一个。** `ViewHost` 经 context 把它往下传，读地址的一切——打开的视图、打开的记录、仪表盘的筛选与页签——在且仅在对象换新时重读。原地修改的路由器永远看不到移动；每次渲染都新建的会每次都重读地址。用 `useMemo` 按 location 的各部分建它，`useReactRouter` 就是这样做的。`go` 与 `href` 在调用那一刻读取，所以每次都可以是新函数。

`useReactRouter()`（`/react-router` 入口）把 React Router 交给 `ViewHost` 的 `router`，要放在它的 `RouterProvider`（或任何路由组件）里面：路径相对于它的 `basename`，和它自己的链接一样。挂载在没有可分享页面 URL 的纯内存 `MemoryRouter` 中时传入 `{ shareable: false }`（`href` 返回 `null`，隐去“复制链接”）。React Router 是可选的 peer，只有这个入口加载它。

```ts
export interface ViewRouter {
  go(path: string, options?: { state?: unknown; replace?: boolean }): void;
  href(path: string): string | null;
  readonly location: ViewLocation;
}
export declare function useReactRouter(options?: {
  shareable?: boolean;
}): ViewRouter;
```

## 声明的操作 {#api-actions}

操作是代码，从不被保存：宿主说做什么、什么时候能做、用什么话说；引擎负责摆放——行里、选择上、记录详情里——先问、几条几条地执行、报告结果。`actions()` 检查列表：每个操作有唯一的 id、标签和 `run`。这里写错是宿主的代码错了，所以立刻抛出。

<!-- typecheck-context
declare const commands: { ship(orderId: string): Promise<void> }
-->

```ts
import { actions, text, type RecordRow } from '@ahoo-wang/wow-view-engine';

const paid = (row: RecordRow) =>
  (row.data.state as { status?: string } | undefined)?.status === 'PAID';

export const orderActions = actions([
  {
    id: 'ship',
    label: text('orders.ship'),
    // 行里的按钮；其余的进行末「⋯」菜单。
    primary: true,
    // true，或者为什么不能：原因显示在禁用的按钮上，选择按它分成能与不能两组。
    available: row => (paid(row) ? true : text('orders.notPaid')),
    // 例行、但发出去收不回：一张也先问，不用危险色。
    confirm: { title: text('orders.shipTitle') },
    run: row => commands.ship(String(row.key)),
  },
]);
```

`available` 读的字段要在行里：一页记录只取视图显示的字段，所以判断读的字段不在列里时，定义要写 `record.rowFields`（见[行里取回哪些字段](./definitions#api-RecordCapability)），否则操作一直禁用。

| 成员 | 作用 |
|---|---|
| `id`、`label` | 在同一个绑定的操作里唯一的 id；标签可以是 `text(key)` |
| `run(row, input, options)` | 给一条记录发命令。要在读模型反映它之后才 resolve——Wow 命令等它的快照，即默认的等待计划（或宿主投影需要的那一跳）——因为引擎紧接着会重读视图。命令被拒时抛出，抛出的东西按来源自己的原因读。命令是写入，所以要幂等：超时或断网后结局无人知道，读者被告知去核对，可能再按一次。引擎不再等待时——过了 `timeout`，或读者停下这次运行——`options.signal` 被 abort，所以还没发出的命令可以取消 |
| `available(row, context)` | 记录现在能接受命令时为 `true`，否则说明原因。已知输入时带着输入问，所以一个选择可以拒绝某个选项、提供其余的 |
| `hidden(row, context)` | 这条记录根本不显示这个操作——读者无权做——区别于 `available` 显示为禁用并说明原因 |
| `changesAt(row, context)` | `available` 下一次自己变化的时刻（`Date`）；引擎到时重问，宿主不用自己的计时器 |
| `confirm` | 先问；可以是输入与 `rows` 的函数，`rows` 是问句所数的记录（按下的那条，或选择里能接受命令的那些，一条都不能时是全部）。措辞里 `{count}` 是记录数（有 `-one` 形式给区分单数的语言），`{value}` 是选择的选项，`{record}` 是单条时的记录名（定义的 `record.rowName`），没有就是记录键；其他 `{name}` 取自它自己的 `values`。`ask: 'always'`（缺省）单条也问；`'bulk'` 只有选择才问。选择总是问 |
| `form` | 命令除记录外还要的东西。只有一个带选项字段的表单就是一个选择：选项直接列在菜单里，选中的就是输入。字段的 `check(value)` 在发送之前拒绝服务一定会拒绝的值，理由写在字段下面 |
| `moves` | 这个命令设置的记录字段，供按它分栏的看板视图用：卡片拖到另一栏，就以那一栏的值为输入执行命令（`{ [moves]: value }`），`available` 也带着这个输入问，所以规则可以只拒某一个阶段。再给一个只有这个字段的表单（选项是各阶段），卡片的菜单就提供同一个移动——键盘移卡片走它。表单问了别的，`actions()` 拒绝 |
| `needs` | `run` 原样发送的记录字段——目标的 id、它的租户。视图的数据源把其中一个遮蔽、或从不交出时，这条记录说不出它指的是哪个目标：操作在那里被拒绝，并说明原因。引擎自己的界面都读它；宿主自己的界面把视图作为 `runtime` 传给 `useRecordActions` |
| `on` | 在哪里提供：`row`、`bulk`、`detail`；缺省处处都有 |
| `primary` | 读者最常按的那个：行里的按钮，不在菜单里 |
| `tone` | `default` 或 `danger` |
| `done` | 结局行对命令已完成的记录说什么，代替「已完成」：一个键或一句话，用 `{count}` 与 `{record}` 说。`run` 在命令被请求、而非执行完时就 resolve 的，照实说：`'{count} 已发往所属服务'` |
| `timeout` | 一条记录的 `run` 等多久（毫秒）。过了就不再等，把结局报告为未知——它可能已经接受了命令——而不是让界面一直忙着。缺省不设期限 |

```ts
export declare function actions(list: readonly RecordAction[]): RecordActions;

export interface RecordAction {
  available?(row: RecordRow, context: ActionContext): Availability;
  changesAt?(row: RecordRow, context: ActionContext): Date | null | undefined;
  readonly confirm?: ActionConfirm | ((input: ActionInput, rows?: readonly RecordRow[]) => ActionConfirm);
  readonly done?: string;
  readonly form?: ActionForm;
  hidden?(row: RecordRow, context: ActionContext): boolean;
  readonly id: string;
  readonly label: string;
  readonly moves?: string;
  readonly on?: readonly ActionPlace[];
  readonly primary?: boolean;
  run(row: RecordRow, input: ActionInput, options: { signal: AbortSignal }): Promise<unknown>;
  readonly timeout?: number;
  readonly tone?: ActionTone;
}

export interface ActionConfirm {
  action?: string;
  ask?: 'always' | 'bulk';
  body?: string;
  title: string;
  tone?: ActionTone;
  values?: Readonly<Record<string, string>>;
}

export interface ActionFormField {
  check?(value: unknown): Availability;
  initial?: string | number | boolean;
  input?: 'text' | 'number' | 'boolean';
  label: string;
  options?: readonly FieldOption[];
  required?: boolean;
}
```

### 服务拒绝了填写的内容 {#api-ActionInputError}

`check` 在发送前说出服务已知会拒绝的值；最后的判断仍在服务。服务拒绝的是输入而不是记录时——读不懂的值、超出范围的数——`run` 抛出 `ActionInputError`，带上它的理由，能分辨时还带上被拒的字段。表单会在被拒的那些记录上回来，保留填写的内容：点名的字段标出理由，只要字段还是被拒的那个值理由就一直在，键盘落在第一个上；没有点名表单字段的理由写在所有字段上方。其他失败照常关闭表单，在结果行里报告。选择不画表单，所以不会回来。

```ts
export declare class ActionInputError extends Error {
  constructor(reason: string, fields?: Readonly<Record<string, string>>);
  readonly fields: Readonly<Record<string, string>>;
  readonly reason: string;
}
```

在测试里不用屏幕就能钉住这些规则：[`actionHarness`](./testing#api-actionHarness)。

## 措辞 {#api-MessagesProvider}

模型只带 `code` 和 `params`，不带任何文案，这让应用能翻译或改写其中任何一句。措辞目录是另一半：一张扁平的表里有两个命名空间——issue 的 `code`，以及组件自己写的文字用的 `label.*` 键。缺了的键回落成键本身，所以缺口显示为它一直显示的那个 code，而不是什么都没有。

- `en` 与 `zhCN` 是引擎自带的两份目录，逐键对应。宿主改几句时铺开一份、再覆盖要改的键，如下面的例子。
- 改写引擎自己的键时写 `satisfies MessageOverrides`：引擎改名或删掉的键在宿主那边成为编译错误，而不是悄悄回落成引擎的句子。宿主自己的键（定义的 `text(key)`）另放在开放的 `ViewMessages` 里。消息键与 issue code 都是 `@experimental`：次版本可能新增、改名或删掉一个，所以改写要由编译器核对。
- `ViewSurface`（每个工作台与嵌入都用它）会渲染 `MessagesProvider`，所以把 `messages` 交给 `ViewHost` 或界面就够了；`MessagesProvider` 单独存在，是给用组件拼自己界面的宿主。每个 Provider 合并在上一层之上，而不是合并在缺省目录之上。

```ts
import { zhCN, type MessageOverrides, type ViewMessages } from '@ahoo-wang/wow-view-engine/ui';

const engineWords = { 'label.filter.apply': '确定' } satisfies MessageOverrides;

export const messages: ViewMessages = {
  ...zhCN,
  ...engineWords,
  'orders.title': '订单',
};
```

```ts
export interface MessagesProviderProps {
  children: import('react').ReactNode;
  locale?: string;
  messages?: ViewMessages;
}
export declare function MessagesProvider(input: MessagesProviderProps): import('react').JSX.Element;
export type ViewMessages = Readonly<Record<string, string>>;
export type MessageOverrides = Partial<Record<MessageKey, string>>;
```

## 完整可运行版本

- Storybook 的[接入导览](/storybook/?path=/docs/view-engine-接入导览--docs)：宿主、绑定、两个声明的操作、两种语言与一个内存路由器。
- 源文件：[`OrdersHost.tsx`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/storybook/stories/view-engine/integration/OrdersHost.tsx)、[`orderActions.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/storybook/stories/view-engine/integration/orderActions.ts)、[`memoryRouter.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/storybook/stories/view-engine/integration/memoryRouter.ts)。
