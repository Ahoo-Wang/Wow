---
title: 视图存在哪里
description: 读者保存的视图和偏好放在哪里：内存、一个浏览器，或 Wow 的视图存储服务；怎样接上 WowViewStore、谁能写入，以及怎样自己实现一个存储。
---

# 视图存在哪里

定义以及它们声明的系统视图是代码，随前端发布。读者在页面上做出的东西是数据：保存的视图（各自是一份完整的记录视图、分析或仪表盘配置），以及每个读者在每份定义上的偏好。引擎通过同一个端口 [`ViewStore`](../../reference/typescript/wow-view-engine/store.md#api-ViewStore) 读写这两者，所以换一个存放位置不会改动任何页面。

```mermaid
flowchart LR
    Engine["ViewEngine"] --> Port["ViewStore"]
    Port --> Memory["MemoryViewStore<br>内存"]
    Memory -.-> Local["localStorageSnapshot<br>一个浏览器"]
    Port --> Wow["WowViewStore"]
    Wow --> Service["视图存储服务<br>platform/view-store"]
    Port --> Custom["你自己的 ViewStore"]
```

## 按谁必须看到保存的视图来选择 {#choose-by-who-must-see-a-saved-view}

| 存储 | 适用于 | 说明 |
| --- | --- | --- |
| [`MemoryViewStore`](../../reference/typescript/wow-view-engine/store.md#api-MemoryViewStore) | 测试、演示、没有保存视图的页面 | 刷新后丢失 |
| 带 `localStorageSnapshot(key)` 的 `MemoryViewStore` | 开发；每个人各自单独使用的工具 | 只在一个浏览器里 |
| `@ahoo-wang/wow-view-store` 中的 `WowViewStore` | 其他所有情况：个人、共享和系统视图由 Wow 的视图存储服务保存 | 这个服务本身就是一个 Wow 服务 |
| 你自己的 `ViewStore` | 视图必须放在一个不是 Wow 的后端里 | 见[下文](#a-store-of-your-own) |

无论选哪种，都有两条规则成立，引擎的冲突处理就建立在它们之上：

1. **乐观 revision。** 每次写入都带着它读到的 revision。不一致时以 `CONFLICT` 拒绝，并带上存储当前持有的内容，由读者选择：采用对方的、覆盖对方的，或者另存一份。
2. **幂等的请求 ID。** 一次逻辑写入只有一个请求 ID；超时后的重试复用它，存储用第一次的结果回答，而不是写两次。

## 内存，或一个浏览器 {#in-memory-or-in-one-browser}

`MemoryViewStore` 严守规则，而不是图方便：过期的 revision 会冲突，重放的请求 ID 返回第一次的结果，列表的顺序以及对定义 ID、标题、配置和偏好的检查都与服务端相同，不是它签发的列表游标或 revision 以 `INVALID` 拒绝，什么也不改变的写入（改成视图已有的标题、与已存储相同的偏好）按原样回答、不耗费 revision，因为服务端对它不记录任何东西。信号已经中止的调用什么也不做，重放的请求 ID 也一样，以 `UNAVAILABLE` 拒绝，就像 `WowViewStore` 拒绝一个没有发出的请求。它的 revision 与 `WowViewStore` 的相同：个人或共享视图的 revision 与偏好的 revision 都是计数（`'0'`、`'1'`……），所以其他任何字符串（包括 `'01'`）都是 `INVALID`，以其他字符串预置时抛出指明它的 `RangeError`；存储的系统视图的 revision 不透明，就像服务对其内容的哈希，所以那里的其他字符串是 `CONFLICT`。对它正确的代码，对真实的后端也表现一致。下面的例子预置了一个存储的系统视图，并且只允许管理员编辑系统视图：

<!-- typecheck: file=memoryStore.ts -->
<!-- typecheck-context
import type { RecordViewConfig } from '@ahoo-wang/wow-view-engine';
declare const openOrders: RecordViewConfig;
declare function isAdmin(): boolean;
-->

```ts
import { MemoryViewStore } from '@ahoo-wang/wow-view-engine';

export const memoryStore = new MemoryViewStore({
  instances: [
    {
      id: 'orders-open',
      definitionId: 'orders',
      title: 'To ship',
      scope: 'system',
      // `stored`: a system view the store keeps and can edit; without it,
      // a read-only configured view.
      stored: true,
      revision: '1',
      config: openOrders,
    },
  ],
  permissions: () => ({
    createPersonal: true,
    createShared: true,
    reorder: true,
    setDefault: true,
    // Left out, it is a refusal: system views are read-only by default.
    editSystem: isAdmin(),
    instance: () => ({ save: true, rename: true, delete: true }),
  }),
});
```

在有后端保存视图之前，`localStorageSnapshot(key)` 把内存存储作为一个 JSON 文档保存在浏览器的 `localStorage` 里：

<!-- typecheck: file=devStore.ts -->

```ts
import {
  localStorageSnapshot,
  MemoryViewStore,
} from '@ahoo-wang/wow-view-engine';

export const devStore = new MemoryViewStore({
  snapshot: localStorageSnapshot('my-app:views'),
  local: true,
});
```

`local: true` 告诉引擎这些视图仅供本浏览器使用：禁止共享与变更受众，保存副本时不再询问可见范围，也不生成分享链接。浏览器拒绝写入（如配额满）时返回 `UNAVAILABLE`。多标签页之间不会互相覆盖：每次写入前都会重新读取文档、合并其他标签页的改动，并拒绝过期的写入。运维控制台、分析目录控制台和 Wow Insights 默认均采用此方式（`wow.console.view-store.enabled: false`）；接入 `platform/view-store` 的配置见[通过 `console-relay` 持久化视图](../../data/insights#persisting-views-with-console-relay)。

## 在 Wow 的视图存储上 {#wowviewstore-views-on-a-wow-service}

Wow 的视图存储服务 `platform/view-store` 把保存的视图、偏好和数据集措辞保存为 Wow 聚合。前端通过 `WowViewStore`、借助从服务的 Manifest 生成的客户端访问它。

### 接上它 {#wire-it}

`WowViewStore` 与每个 Wow 客户端一样接收 wow-client 的选项（一个 fetcher，以及可选的网关 `basePath` 与服务的 `defaultWaitMs`），以及可选的 `permissions`。**它不接收租户、所有者、用户或应用**：fetcher 的拦截器携带是谁在请求，就像应用的其他每个请求一样。服务从调用方获取租户和所有者，并把每个视图放在请求获得授权的那个应用里。

<!-- typecheck: file=viewStore.ts -->
<!-- typecheck-context
declare function hasRole(role: string): boolean;
-->

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { CoSecConfigurer, CoSecTokenRefresher } from '@ahoo-wang/cosec-fetcher';
import {
  isSystemInstanceId,
  type ViewPermissions,
} from '@ahoo-wang/wow-view-engine';
import { WowViewStore } from '@ahoo-wang/wow-view-store';

// The gateway in front of the view store service. The token, issued for this
// front end's app, is what puts the views in that app: no header names it.
const fetcher = new Fetcher({ baseURL: 'https://api.example.com', timeout: 30_000 });
new CoSecConfigurer({
  tokenRefresher: new CoSecTokenRefresher({
    fetcher: new Fetcher({ baseURL: 'https://api.example.com' }),
    endpoint: '/auth/refresh',
  }),
}).applyTo(fetcher);

/** The roles the service checks: the shared views' writer, the system views' writer. */
const SHARED_WRITER = 'view-store.shared-writer';
const SYSTEM_WRITER = 'view-store.system-writer';

function permissions(): ViewPermissions {
  const sharedWriter = hasRole(SHARED_WRITER);
  return {
    createPersonal: true,
    createShared: sharedWriter,
    reorder: true,
    setDefault: true,
    // Publish, edit and unpublish stored system views; left out, refused.
    editSystem: hasRole(SYSTEM_WRITER),
    instance: id => {
      // A system view declared in code is always read-only.
      const editable = !isSystemInstanceId(id);
      return {
        save: editable,
        rename: editable,
        delete: editable,
        changeAudience: editable && sharedWriter,
      };
    },
  };
}

export const store = new WowViewStore({ fetcher, permissions });
```

把 `store` 交给 `new ViewEngine({ store, resources })`。

### 所有者就是受众 {#the-owner-is-the-audience}

个人视图属于读者。共享视图属于保留的所有者 `(shared)`，存储的系统视图属于租户 `(platform)` 的所有者 `(system)`；存储用 `Wow-Scope` 请求头以它们的身份行事。这个请求头授予的仅此而已：它们是服务保留的目标，服务的任何调用方都能指明，它们不能到达别的租户或别的作用域。服务的运维路由不读取 `Wow-Scope`，所以会拒绝指明它们的请求（`400 wow.request.malformed`）。“设为共享”和“设为个人”原地把视图移给另一个所有者，保留它的 id，所以展示它的仪表盘会继续展示它。

偏好和数据集的措辞每个空间一份：身份指明了空间的读者读写那个空间的，未指明空间的读者读写不属于任何空间的，所以读者在一个空间里设置的既不会出现在另一个空间里，也不会挡住另一个空间里的设置。指明保留的所有者 `(shared)` 时，读者的空间不变，所以共享视图和共享偏好也按空间分开。

每个读者都能读共享视图和存储的系统视图。写共享视图（包括把个人视图共享出去）、共享偏好和租户的数据集措辞需要角色 `view-store.shared-writer`；写系统视图需要 `view-store.system-writer`，它是平台角色，只对租户 `(platform)` 的调用方有效：别的租户的调用方持有它时，每个请求都被拒绝（[平台角色](../../operate/security#platform-roles)）。服务为每次写入授权；前端的 `permissions` 只决定哪些按钮可用，所以要按同样的角色回答它，否则会有按钮可用、写入却被拒绝。

| 权限 | 按钮 | 不提供时 |
| --- | --- | --- |
| `createPersonal`、`createShared` | 另存为个人视图或共享视图 | 必填 |
| `reorder`、`setDefault` | 调整顺序、设为默认 | 必填 |
| `instance(id).save`、`rename`、`delete` | 保存、重命名、删除视图 | 必填 |
| `instance(id).changeAudience` | 设为共享、设为个人 | 允许 |
| `editSystem` | 发布为系统视图；编辑和取消发布存储的系统视图 | **拒绝** |
| `editDatasetWording` | 编辑定义的数据集的措辞：标题、记录名词与字段标签 | **拒绝** |

`editSystem` 与 `editDatasetWording` 是不提供即拒绝的权限：系统视图会到达每个租户的每个读者，数据集的措辞会到达租户在其空间里的每个读者，所以只有明确说明的宿主才开放它们。

### 系统视图 {#system-views}

一份定义的视图列表合并来自三个地方的系统视图：

| 来源 | 在哪里 | 谁能修改 |
| --- | --- | --- |
| 代码 | 定义的 `views`，id 为 `system:…` | 没有人：要发版 |
| 配置 | 服务的 `wow.view-store.system-views` | 没有人：要重启 |
| 存储 | 租户 `(platform)` 中所有者 `(system)` 的视图 | 拥有 `editSystem` 的读者，立即生效 |

把一个视图发布为系统视图会复制一份；源视图保持原样。系统视图从不改变受众。

租户用一个与系统视图同 id 的已保存视图覆盖它。`GET /view-store/views/{id}` 先回答已保存的视图，再回答同 id 的系统视图。`CreateView` 只拒绝以 `system:` 开头的 id（它留给代码中声明的视图），所以配置的或存储的系统视图的 id 可以被占用。这个 id 的共享视图由该租户与应用的共享写入者创建，它代替系统视图回答该租户与应用的每个用户。这个 id 的个人视图只为它的所有者代替系统视图。删除这个已保存的视图，系统视图就重新回答。视图存储的契约测试守着这条规则：`ViewStoreContract`'s `a view by id should be read personal, then shared, then system, in the caller's application`。

### 很长的列表 {#long-lists}

引擎一页一页地读一个定义的已保存视图，至多读 `RuntimeLimits.maxListedViews` 个（缺省 1000）。超过的定义列出前 1000 个，视图列表与「管理视图」写明「只列出前 1000 个视图；其余的凭链接仍能打开」：上限之外的视图仍能从它的地址或仪表盘打开。定义的视图更多的宿主调高这个上限（`new ViewEngine({ limits: { maxListedViews: 5000 } })`）。

### 写入与重试 {#writes-and-retries}

- 每次写入都把端口的请求 ID 作为 `Wow-Request-Id`、把 revision 作为 `If-Match` 发送，并等待快照。服务对请求 ID 去重（包括创建），所以重试得到的是第一次尝试的结果。结果未知的写入保留它的请求 ID、一直是未知，直到某次重试的答复来自处理写入之处：网关的拒绝、登录过期、服务准入时的拒绝都不算。
- 过期的 revision 是 `CONFLICT`，并带上视图现在的样子。
- 服务答出一个定义的全部系统视图，存储的照存的给出；共享与个人视图分页读取。引擎总共至多读 `maxListedViews` 个（[很长的列表](#long-lists)），超出的视图仍可按 id 读取。
- **读取新鲜度（`Wow-Freshness`）**：`GET /view-store/system-views`、`GET /view-store/views/{id}` 与快照游标查询均返回 `Wow-Freshness` 响应头。`WowViewStore` 按 `current < unknown < rebuilding < behind` 合并各次请求的最差值，经 `ReadOptions.onFreshness` 在 `list`、`get`、`getPreferences` 中上报（缺少或无法识别响应头时报 `unknown`）。引擎在 `ViewListing.freshness`、`OpenOptions.onFreshness`、`useViewList` 与 `useOpenView` 中透传该状态，并在存储处于 `rebuilding`、`behind` 或 `unknown` 时于视图列表、切换菜单、管理视图弹窗及已打开视图的状态栏展示明确的新鲜度提示。

### 错误 {#errors}

每次拒绝都是一个 [`ViewStoreError`](../../reference/typescript/wow-view-engine/store.md#api-ViewStoreError)。存储先读取服务的错误码，只有在没有返回已知错误码时才看 HTTP 状态：

| 代码 | 来自 | 含义 |
| --- | --- | --- |
| `CONFLICT` | `wow.aggregate.version-mismatch`、`wow.command.request-id-reused`；409、412 | 有人先写了 |
| `NOT_FOUND` | `wow.aggregate.not-found`、`wow.aggregate.deleted`；404、410 | 视图不在了，或者调用方无权看到 |
| `FORBIDDEN` | `wow.auth.*`、`wow.aggregate.forbidden`、只读的系统视图；401、403 | 调用方无权修改 |
| `INVALID` | 视图存储的校验、缺少应用、`wow-client` 发送前拒绝的请求（`WowRequestError`）；400、422；服务的决策抛了异常，即 500 | 请求本身构造有误，或服务执行不了它 |
| `UNAVAILABLE` | 可重试的问题（已经了结命令的除外）、超时、没有回答 | 结果未知：用同一请求 ID 重试是安全的 |
| `UNSUPPORTED` | 没有服务错误码的 404；网关自己的码不算 | 服务端不提供视图存储 |

服务自己的错误码保存在 `detail.code` 里；`WowViewStoreErrorCodes` 列出了视图存储的错误码。引擎会处理所有这些错误；不要包装它们。

## 在 `createWowViewApp` 创建的应用里 {#in-a-view-app}

`createWowViewApp` 从 `store` 选项接收存储，用哪一个只裁定一次。每次读写都等待这个裁定，所以视图不会写进列表不读取的存储：

| `store` | 视图保存在哪里 |
| --- | --- |
| `'local'`（默认）、`{ kind: 'local', ... }` | 当前浏览器；不询问服务端 |
| `'ephemeral'`、`{ kind: 'ephemeral', seed }` | 内存，离开页面为止 |
| 一个存储，例如 `WowViewStore` | 就是这个存储，从不换成别的：它的服务端说没有视图存储时，`ready()` 与每次调用都以 `UNAVAILABLE` 失败 |
| `{ kind: 'auto', remote, fallback }` | `remote`；服务端说没有视图存储时用 `fallback`（`'local'` 或 `'ephemeral'`） |

只有 404、501 或 `available: false` 才表示没有视图存储。超时、服务端错误、拒绝调用方或格式不对的回答都是失败，`ready()` 随之失败。用 `{ kind: 'auto' }` 时列表也会失败，而不是用浏览器里的视图代替服务端的；您给定的存储仍可读取。下一次 `ready()` 或下一次调用会重新询问。

存储能回答 `capabilities()` 时，读者能做什么按服务端对每个视图受众的回答决定，并与存储自己的 `permissions` 同时成立。服务端回答之前，不提供任何写操作。

## 自己实现一个存储 {#a-store-of-your-own}

不适用于 Wow 后端：`WowViewStore` 已经处理了重放、受众移动、系统视图版本和错误码，这些正是手写存储容易出错的地方。只为其他后端写 `ViewStore`：

- 实现 `list`、`get`、`create`、`save`、`rename`、`delete`、`getPreferences` 和 `setPreferences`。`changeAudience` 和 `permissions` 是可选的。
- 守住两条规则：过期的 revision 抛出带当前实例的 `CONFLICT`；重复的请求 ID 返回第一次的结果。
- `list` 一页一页地答：`{ items, nextCursor }`，第一页不带 `cursor`，之后每页带上一页的 `nextCursor`，最后一页之后为 `null`。顺序跨页不变（系统、共享、个人，各按最早创建的在前）。每个读都收 `{ signal }`，每个写都收 `{ requestId, signal }`；把 signal 交给请求。
- 绝不签发以 `system:` 开头的 id，也不把已删除视图的 id 给别的视图：看板和偏好仍引用着它，会在原处显示新的视图。
- 不是你签发的列表游标或 revision 以 `INVALID` 拒绝：它是格式错误，而不是过期。
- 把后端的失败映射到引擎认识的错误码；拒绝是在后端查请求 ID 之前给出的（例如网关的 400，或 401），就设 `undecided: true`，说这一次什么都没有提交的答复（例如 429，或写入之前的读取失败）也设：重试时，只要前面某一次可能已经执行，引擎就让这次写入保持未知，而不是当作被拒绝。让后端说明它查过了：在答复里把这个 ID 带回来。后端查过这个 ID 并拒绝了写入、只是其后的读取失败时，设 `undecided: false`：没有哪一次尝试还悬着；其他拒绝之后读取失败时，设 `true`。写入已经落库、只是读不回来时，不管是什么拒绝了这次读取，都是 `UNAVAILABLE`：

<!-- typecheck: file=storeErrors.ts -->

```ts
import {
  ViewStoreError,
  type ViewStoreErrorCode,
} from '@ahoo-wang/wow-view-engine';

const BY_STATUS: Record<number, ViewStoreErrorCode> = {
  400: 'INVALID',
  401: 'FORBIDDEN',
  403: 'FORBIDDEN',
  404: 'NOT_FOUND',
  409: 'CONFLICT',
  410: 'NOT_FOUND',
  412: 'CONFLICT',
  422: 'INVALID',
};

/**
 * One failed answer, as an error the engine reads; `decided` when the backend
 * had looked the write's request id up before it answered.
 */
export function storeError(
  status: number,
  message: string,
  decided: boolean,
): ViewStoreError {
  const code = BY_STATUS[status] ?? 'UNAVAILABLE';
  // The server answered but could not handle it: the engine says "cannot
  // handle it right now" rather than "cannot reach the server".
  if (code === 'UNAVAILABLE')
    return new ViewStoreError(code, message, {
      reachable: true,
      // Nothing took a 429: it leaves no write open.
      ...(status === 429 ? { undecided: true } : {}),
    });
  // A refusal of this attempt alone leaves an earlier one unknown.
  return new ViewStoreError(code, message, decided ? {} : { undecided: true });
}
```

### 运行一致性测试套件 {#run-the-conformance-suite}

这个端口有一套一致性测试，`MemoryViewStore` 和 `WowViewStore` 都会运行：列表、可见性、写入、过期的 revision、系统视图、重放、偏好、受众变更。它是仓库里的一个测试文件 [`viewStoreConformance.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-view-engine/test/conformance/viewStoreConformance.ts)，没有发布到 npm。从你所用版本的 tag 复制它，把它的 import 指向这个包，声明你的存储能做什么，然后接上它：

<!-- typecheck: skip — imports the test file copied from the repository and your own store -->

```ts
import { describeViewStoreConformance } from './viewStoreConformance';
import { MyViewStore, openTestBackend } from '../src/myViewStore';

describeViewStoreConformance({
  name: 'MyViewStore',
  capabilities: {
    owners: true, // two owners are two users
    personalViews: true,
    changeAudience: true, // implements the optional changeAudience
    idempotentCreate: true, // a replayed create answers the first view
    systemViews: { definitionId: 'conformance-system' }, // the backend serves at least one read-only system view for it
    storedSystemViews: true, // create({ scope: 'system' }) keeps an editable system view
  },
  connect: async () => {
    const backend = await openTestBackend();
    return ({ owner }) => new MyViewStore({ backend, owner });
  },
});
```

没有声明的能力，会按名字跳过需要它的用例。
