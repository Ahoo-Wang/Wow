# `@ahoo-wang/wow-view-store`

[![npm version](https://img.shields.io/npm/v/@ahoo-wang/wow-view-store.svg)](https://www.npmjs.com/package/@ahoo-wang/wow-view-store)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
[![文档](https://img.shields.io/badge/docs-wow.ahoo.me-4f46e5.svg)](https://wow.ahoo.me/zh/typescript/view-engine/storage)

[English](./README.md)

**将个人、共享与系统视图、用户偏好及租户级数据集措辞持久化到 Wow 视图存储服务（`platform/view-store`）——内置乐观修订号、幂等请求 ID，零租户/所有者参数样板。**

`WowViewStore` 通过从服务 Manifest 生成的客户端实现 [`@ahoo-wang/wow-view-engine`](../wow-view-engine/README.zh-CN.md) 的 `ViewStore` 端口，并配套提供 `datasetCatalogOf` 与 `WowDatasetWordings` 接入运行时数据集。随 Wow 同 tag、同版本号与视图引擎一起发布。

> **兼容性。** 从 10.0.0 起，只有主版本才会破坏公开面（入口的导出与错误码），它的发布说明
> 逐条列出每个破坏与迁移步骤。Wow 包请停在同一个次版本上，见[版本范围](https://wow.ahoo.me/zh/typescript/compatibility#version-ranges)。

## 使用

peer 依赖：`@ahoo-wang/fetcher`、`@ahoo-wang/wow-client` 与 `@ahoo-wang/wow-view-engine`，以及它们声明的
peer，由宿主一并安装：`@ahoo-wang/fetcher-eventstream`（wow-client 的），以及视图引擎自己的入口需要时的可选
`react`、`react-dom`、`react-router` 与 `mingo`。Node `>=22.12.0` 或当前的浏览器；TypeScript 6 或更高。

`WowViewStore` 与每个 Wow 客户端一样接收 wow-client 的选项（一个 fetcher，以及可选的网关 `basePath` 与服务的
`defaultWaitMs`），以及可选的、决定按钮的权限。它不接收租户、用户或应用：服务从主体
（principal）取得它们，fetcher 的拦截器像宿主的其他 Wow 请求一样带上它们。定义的数据源就是查询路由的
客户端本身，`datasetCatalogOf` 列出服务的数据集，`WowDatasetWordings` 保存租户对它们的措辞。

<!-- typecheck-context
import type { ViewDefinition, ViewPermissions } from '@ahoo-wang/wow-view-engine';
declare const orders: ViewDefinition;
declare const permissionsFromRoles: (definitionId: string) => ViewPermissions;
-->

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { DatasetClient, SnapshotQueryClient } from '@ahoo-wang/wow-client';
import { DatasetResources, ViewEngine } from '@ahoo-wang/wow-view-engine';
import {
  WowDatasetWordings,
  WowViewStore,
  datasetCatalogOf,
} from '@ahoo-wang/wow-view-store';

// fetcher 的拦截器带上授权：为这个前端的应用签发的令牌，视图存储按应用保存数据
// （CoSec 8 不读取 `CoSec-App-Id`）。路径里不出现租户与 owner。
const fetcher = new Fetcher({ baseURL: 'https://api.example.com' });

const engine = new ViewEngine({
  store: new WowViewStore({ fetcher, permissions: permissionsFromRoles }),
  resources: [
    {
      definition: orders,
      // 任何查询路由的客户端都是数据源：生成的 `…SnapshotQueryClient` 同样如此。
      source: new SnapshotQueryClient(
        { context: 'sales', name: 'order' },
        { fetcher },
      ),
    },
  ],
});

// 服务的数据集（`GET /wow/dataset`），按租户的措辞注册。
const datasets = new DatasetResources(engine, {
  catalogs: {
    ...datasetCatalogOf(new DatasetClient({ fetcher })),
    wordings: new WowDatasetWordings({ fetcher }),
  },
});
await datasets.refresh();
```

`permissions` 只决定按钮是否可用，从不决定写入能做什么：每次写入由服务授权。`createShared` 与
`changeAudience` 按能写保留 owner `(shared)` 的角色给出（出厂为 `view-store.shared-writer`）——新建共享视图、
认领共享视图和共享个人视图都需要它。不给时一切都允许——但引擎的 `editSystem`（发布、编辑与撤下存储的系统视图）
除非宿主明确答 `true`，否则关闭：按能写 `(platform)` 下 `(system)` 的角色给出。

`WowDatasetWordings` 保存租户对数据集的措辞（视图引擎的数据集覆盖：标题、记录名词、字段标签、顺序与收窄），
每个数据集、每个应用一份。`DatasetResources` 每次刷新前读取它，按存储的措辞注册每个数据集，并在宿主授予
`editDatasetWording` 时给视图管理器加上措辞页。`set(dataset, wording, revision, { requestId })` 在期望的
修订号上整体写入一份（从未写过的为 `'0'`），`clear` 删除它。

### 存储怎样与服务交互

- **谁在请求**来自主体；共享视图以保留 owner `(shared)` 写入，存储的系统视图以 `(platform)` 下的 `(system)`
  写入，由存储自己用 `Wow-Scope` 说明。
- **写入**以 `Wow-Request-Id` 带上端口的请求 id，以 `If-Match` 带上修订号；服务按请求 id 对每次写入去重，
  创建也一样，所以任何标签页的重试都得到第一次的结果。把视图设为共享或个人时，会等服务把它移到新 owner 的 saga。
- **错误**按 problem 的 `code` 读取：`ViewStoreError` 以 `detail.code` 带着它（`WowViewStoreErrorCodes`
  列出视图存储自己的码），服务不提供的路由（没有服务自己的码的 `404`）是 `UNSUPPORTED`。
- **一页的总数**是服务默认的 `BOUNDED` 计数：服务经 HTTP 拒绝精确总数。

## 文档

| 想做的事                                                          | 读                                                                                                        |
| ----------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------- |
| 选择视图放在哪里、接入 `WowViewStore`、给出权限、服务不登录的宿主 | [视图存在哪里](https://wow.ahoo.me/zh/typescript/view-engine/storage#wowviewstore-views-on-a-wow-service) |
| 通过 `console-relay` 接入 Wow Insights 与平台控制台               | [Wow Insights 与联邦数据集](https://wow.ahoo.me/zh/data/insights#persisting-views-with-console-relay)     |
| 按 L1 快速嵌入 / L2 `createWowViewApp` / L3 工作台渐进接入        | [视图引擎核心概念](https://wow.ahoo.me/zh/typescript/view-engine/)                                        |
| 导出、合同、端口发出的每个请求，以及服务端错误怎样映射到端口      | [wow-view-store 参考](https://wow.ahoo.me/zh/reference/typescript/wow-view-store/)                        |

## 测试

- `pnpm --filter @ahoo-wang/wow-view-store test`——对着内存中的服务的单元测试、公开面与 API 报告。
- 端口的一致性测试套件对着视图存储服务跑 `WowViewStore`，另有租户与应用的隔离测试；
  `pnpm --dir typescript/integration-test test` 把服务起在绑定 0 的端口上（`test/view-store/`）。

以 Apache License 2.0 许可。
