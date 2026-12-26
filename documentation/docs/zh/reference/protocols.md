---
title: 线上协议
description: Wow 跨越进程、存储和版本边界写出的结构（事件流、状态事件、Kafka 信封、命令结果、等待信号和集群消息），以及它们的演进规则。
outline: deep
---

# 线上协议

本页列出 Wow 写入存储、写入 Kafka 以及在节点之间传递的结构：每个字段的含义，以及这些结构在版本之间怎样变化。当你从一个不是 Wow 服务的系统消费发布的事件流、自己解码命令结果，或者需要知道一次升级可能改变什么时，读这一页。

JSON 示例由 Wow 自己写出：一个测试对每个示例编码，线上形式一变它就失败。

## 原则 {#principles}

- **事实、视图和传输段分开保存。** 事实，即一次提交的事件流，只写一次，永不修改。视图，例如状态或快照，从事实派生，可以重建。传输段，即一个未结束的等待或追踪上下文，只为投递服务，任何正确性都不依赖它：领域代码和查询永远看不到它，迁移和重放会丢弃它。
- **用名字，不用类。** 命令、事件和错误码由模型的稳定名字标识。类可以重命名或移动，不影响历史。
- **线上用 JSON。** 载荷是 JSON，它们的 schema 在 Manifest 里。数字保持精确的值和小数位：`2.50` 仍是 `2.50`；只有负标度的值写成它所是的整数。
- **每个结构都有格式版本。** 见[格式版本](#format-versions)。

## 名字 {#names}

| 名字 | 形式 | 例子 |
| --- | --- | --- |
| 聚合类型 | `context.aggregate` | `bank.account` |
| 聚合引用（文本形式） | `context.aggregate/tenant/id` | `bank.account/t1/alice` |
| 命令类型 | `context.aggregate.Command` | `bank.account.Deposit` |
| 事件类型 | `context.aggregate.Event` | `bank.account.Deposited` |
| 错误码 | 框架的是 `wow.*`；聚合自己的以其类型为前缀 | `wow.wait.timeout`、`bank.account.insufficient-balance` |
| 提交 ID | `<aggregate reference>@<version>` | `bank.account/t1/alice@2` |

命令类型默认是命令类的简单名，事件类型默认是事件类的简单名；`@Name` 可以覆盖两者。

## 常用值 {#common-values}

这些值出现在大多数结构里。

| 值 | JSON | 说明 |
| --- | --- | --- |
| 聚合引用 | `{"type": {"context", "name"}, "tenantId", "id"}` | 把 ID 留给服务端生成的创建命令，在服务端选定 ID 之前 `id` 为 null。`(none)` 永远不是 ID：写着它的引用会被拒绝。 |
| 作用域 | `{"ownerId", "spaceId"}` | 两者都可以为 null。在命令上是调用方的作用域；在提交或快照上是提交后聚合的作用域。 |
| 因果 | `{"correlationId", "causationId"}` | `correlationId` 是根命令的 ID；`causationId` 是直接原因，对 Saga 的命令是它处理的那次提交。调用方直接发出的命令没有因果，它自己就是根。 |
| 操作人 | `{"id", "tenantId", "actedElsewhere"}` | 提交以谁的名义记录：调用方的主体标识和它自己的租户；它在另一个租户或作用域中行事时 `actedElsewhere` 为 true。 |
| 跳 | `{"stage", "context", "subscription"}` | `stage` 是 `accepted`、`committed` 或 `handled`；只有 `handled` 才有 `subscription`；快照那一跳是 `handled`，`subscription` 为 `wow.snapshot`。 |

时间都是纪元毫秒。

## 实体标签 {#entity-tags}

状态读取回答 `ETag: "<版本>-<摘要>"`：聚合的版本，接着是响应体 SHA-256 的前 64 位，写成 16 个十六进制数字。凡是改变调用方所读内容的变化都会改变标签，而不只是版本。

条件头是 `*`，或逗号分隔的实体标签列表，每个标签是 `"<opaque>"` 或弱标签 `W/"<opaque>"`（RFC 9110 §8.8.3）。`If-Match` 写成其他形式时返回 400 `wow.request.malformed`；无法解析的 `If-None-Match` 会被忽略。

- **命令上的 `If-Match`** 用强比较（RFC 9110 §13.1.1）。强标签指一个版本：或者是状态读取给出的形式（`"3-0123456789abcdef"`），或者只写版本（`"3"`）。聚合处于该版本时命令才执行，否则返回 412 `wow.aggregate.version-mismatch`。一条命令只带一个期望版本：各标签指同一个版本时就是这个版本，指两个及以上不同版本时返回 400 `wow.request.malformed`。弱标签或不指版本的标签（`"03"`、`"2147483648"`）永远不匹配；只含这类标签的列表没有给出版本，所以返回 400 `wow.request.malformed`，而不是版本不匹配。状态标签里的摘要不做比较：由版本决定。分多行给出的 `If-Match` 合成一个列表。`*` 用在总是创建聚合的命令上返回 412；用在其他命令上时，与 RFC 9110 不同，`*` 不增加条件，聚合不存在仍返回 404 `wow.aggregate.not-found`。
- **状态读取上的 `If-None-Match`** 用弱比较（§13.1.2）。忽略 `W/`，`*` 匹配任何状态，标签匹配时回答 304。

每个带标签的应答（状态读取的、查询模型或数据集描述符的，包括它们的 304）都带 `Cache-Control: private, no-cache`（RFC 9111 §5.2.2.4、§5.2.2.7）。谁能读到它取决于调用方，状态读取读到的内容也是：同一个路径在每个调用方自己的租户里指向一个聚合。所以服务前面的共享缓存不存储任何一个；浏览器的缓存可以保留它，但每次都带 `If-None-Match` 重新询问，没有变化时得到 304。

## 事件流 {#event-stream}

事件流就是事实：一条命令产生、由一次追加提交的事件。它是日志的一个条目，存储后端把它的字段排成列或文档字段。

| 字段 | 含义 |
| --- | --- |
| `ref` | 聚合。 |
| `version` | 这次提交之后聚合的版本：第一次提交为 1，之后每次加一。 |
| `commandId`、`requestId` | 产生它的命令，以及该命令的幂等键。 |
| `commandType` | 那条命令的类型名。请求 ID 用于另一种已知命令类型或另一个聚合时被拒绝（滚动升级 `@Alias` 改名期间若任一侧命令名未知且不同，则返回 `503 wow.command.unknown`）；在同一聚合上用于同一类型时，无论命令体是什么都按重试回答（不比较命令体，也不保存其摘要）。 |
| `commitTime` | 提交的时间。 |
| `events` | 每个事件的 `name`、`revision` 和 `body`（事件的数据），按顺序。设置或取消的定时也在其中，即系统事件 `wow.schedule.ScheduleSet` 和 `wow.schedule.ScheduleCancelled`；`ScheduleSet` 的 `command` 是所定时命令的命令体，一个 JSON 对象。 |
| `scope` | 这次提交之后聚合的所有者和空间。 |
| `access` | 聚合的访问属性（`owner` 与 `space` 也在其中）：先是这次提交之后的值，之后随属性变化保持为当前值；未盖章的流为 null。 |
| `accessVersion` | `access` 所属的版本：随提交写入时是这次提交自己的版本，之后某次提交改变了属性时是那次提交的版本。属性的每一份副本（日志、流的索引、Sink 的表）都保留版本更晚的那一份；与 `access` 一同为 null。 |
| `accessEpoch` | 写入 `access` 时所属访问属性遍历认领的纪元（尚未认领时为 `0`）。同一 `accessVersion` 的两次盖章以纪元更高者为准。 |
| `causation` | 命令所属的链，如果它是 Saga 发出的。 |
| `headers` | 准入记录的请求事实（例如 `app_id`），以及 Wow 自身写入流的系统头：携带事件的拒绝写 `wow.rejection.code`、`wow.rejection.message` 与 `wow.rejection.extensions`（JSON 对象，为空时省略），让读者将其与已受理的命令区分开；创建命令声明 `@OccurredAt` 时写 `wow.commit.written-at`（十进制纪元毫秒），出现该头时 `commitTime` 为所声明的时间；命令转换器改写请求时写 `wow.transformed-from`、`wow.transformed-from-id` 与 `wow.transformed-assigned`（由准入分配聚合 ID 时为 `"true"`）；`migrate-data` 从 9.x 补填缺失所有者时写 `wow.migrate.owner`。 |
| `operator` | 提交以谁的名义记录；匿名调用方为 null。 |
| `keyChanges` | 这次提交占用的和放弃的[预留键](../guide/unique-keys)；没有改动任何键时为 null。只有日志保存它们，名为 `key_changes`，是一段 JSON 文本 `{"hold", "reserved": [{"namespace", "digest", "system"}], "released": […]}`：`hold` 是这次提交预留键时所用持有的 id，没有预留键时省略；每个键[只记摘要](../guide/unique-keys#what-is-stored-of-a-key)；空列表和为 false 的 `system` 都省略。任何查询、任何发布的记录都不显示它们。 |

在事实之外，日志条目还有一个**位置**，即它在分区内的序号，并且可能带有**传输段**：未结束的等待的等待上下文，以及追踪上下文。

传输段无论到哪里都只有一种形式，即信封与集群通道嵌入的 JSON 对象 `{wait, trace}`；没有等待、追踪为空时都省略。日志把它当作节点写下的字节原样保存、原样返回，从不解读，所以新版本给它加字段时，任何后端都不用改。

## 日志的存储格式 {#stored-log-format}

每个日志后端都把一个聚合类型的事件流存放在各自的表或集合（`wow_log__<context>__<aggregate>`）里。下面的示例直接取自后端形状测试校验的冻结文件；[事件流](#event-stream)逻辑表尚未列出的字段在各后端下方逐一说明。

### PostgreSQL {#stored-log-postgresql}

表定义（`CREATE TABLE`）：

<!-- sample: backends/postgres/src/test/resources/frozen/postgres-ddl.sql#event_log_aggregate -->

```sql
CREATE TABLE IF NOT EXISTS "wow_log__shop__order" (
    partition integer NOT NULL,
    sequence bigint NOT NULL,
    tenant_id text COLLATE "C" NOT NULL,
    aggregate_id text COLLATE "C",
    version integer,
    command_id text,
    request_id text COLLATE "C" NOT NULL,
    command_type text,
    commit_time bigint,
    events jsonb,
    owner_id text,
    space_id text,
    correlation_id text,
    causation_id text,
    headers text,
    key_changes text,
    transport bytea,
    operator_id text,
    operator_tenant_id text,
    operator_acted_elsewhere boolean,
    access jsonb,
    access_version integer,
    access_as_of_epoch integer,
    CONSTRAINT "wow_log__shop__order__pkey" PRIMARY KEY (partition, sequence),
    CONSTRAINT "wow_log__shop__order__version_key" UNIQUE (tenant_id, aggregate_id, version),
    CONSTRAINT "wow_log__shop__order__request_key" UNIQUE (tenant_id, request_id),
    CONSTRAINT "wow_log__shop__order__shape" CHECK (
        (partition = -1 AND aggregate_id IS NULL AND version IS NULL AND command_id IS NULL AND command_type IS NULL AND commit_time IS NULL AND events IS NULL AND headers IS NULL)
        OR (partition >= 0 AND aggregate_id IS NOT NULL AND version IS NOT NULL AND command_id IS NOT NULL AND command_type IS NOT NULL AND commit_time IS NOT NULL AND events IS NOT NULL AND headers IS NOT NULL)
    )
);
```

一条已提交事件流的行（写入各列的值；`headers` 与 `key_changes` 以 JSON 文本保存，`events` 与 `access` 为 `jsonb`，`transport` 为原始 UTF-8 `bytea` 字节）：

<!-- sample: backends/postgres/src/test/resources/frozen/postgres-rows.json#log_stream_write -->

```json
{
  "tenant_id": "t1",
  "aggregate_id": "ord-1",
  "version": 2,
  "command_id": "cmd-2",
  "request_id": "req-2",
  "command_type": "shop.order.Pay",
  "commit_time": 1760950800000,
  "events": [
    {
      "name": "shop.order.Paid",
      "revision": 1,
      "body": {
        "amount": 19.50,
        "currency": "USD"
      }
    }
  ],
  "owner_id": "u-owner",
  "space_id": "sp-1",
  "correlation_id": "corr-1",
  "causation_id": "shop.cart/t1/c-1@1",
  "headers": {
    "app_id": "checkout-web"
  },
  "key_changes": "{\"hold\":\"hold-1\",\"reserved\":[{\"namespace\":\"order-no\",\"digest\":\"67e8350fa8acce40f76b5bd3c154fe87c0410ad8318f44fe815c7012071053b6\"},{\"namespace\":\"sys-lock\",\"digest\":\"97f3bd9cf8152e977f14049658a9bda19ae80d5c1cf39fe6593f1dcc8935cb51\",\"system\":true}],\"released\":[{\"namespace\":\"order-no\",\"digest\":\"3f9dabfc02f925871a769127d7f1c1ed3f1385e34d81bad263cb7eab1e88d447\"}]}",
  "transport": "{\"trace\":{\"traceparent\":\"00-abc-01\"}}",
  "operator_id": "u-op",
  "operator_tenant_id": "t1",
  "operator_acted_elsewhere": true,
  "access": {
    "owner": "u-owner",
    "space": "sp-1",
    "region": "eu",
    "tags": [
      "vip",
      "gold"
    ],
    "empty": null
  },
  "access_version": 2,
  "access_as_of_epoch": 1
}
```

逻辑事件流表之外的列与约束：

- **`partition`、`sequence`**：日志条目的位置——`partition` 是聚合的日志分区（仅保留 `request_id`、事实列全为 `NULL` 的作废行记为 `-1`），`sequence` 是该分区内单调递增的序号（构成 `PRIMARY KEY`）。
- **`tenant_id`、`aggregate_id`**：展开后的 `ref` 列（聚合类型由表名给出）；`(tenant_id, aggregate_id, version)` 构成唯一键 `version_key`，`(tenant_id, request_id)` 构成唯一键 `request_key`。
- **`owner_id`、`space_id`**：展开后的 `scope` 列。
- **`correlation_id`、`causation_id`**：展开后的 `causation` 列。
- **`operator_id`、`operator_tenant_id`、`operator_acted_elsewhere`**：展开后的 `operator` 列。
- **`access_as_of_epoch`**：`accessEpoch` 的存储列名。
- **`events`、`headers`、`key_changes`、`transport`、`access`**：`events` 与 `access` 为 `jsonb`，`headers` 与 `key_changes` 为 JSON `text`，`transport` 为不透明 UTF-8 JSON `bytea`。
- **`...__shape` `CHECK` 约束**：强制每一行要么是作废行（`partition = -1` 且事件流列全为 `NULL`），要么是完整事件流（`partition >= 0` 且事件流列均非空）。

### MongoDB {#stored-log-mongodb}

一条已提交事件流的文档（Canonical Extended JSON）：

<!-- sample: backends/mongo/src/test/resources/frozen/mongo-documents.json#log_stream -->

```json
{
  "partition": {
    "$numberInt": "3"
  },
  "sequence": {
    "$numberLong": "0"
  },
  "tenant_id": "t1",
  "aggregate_id": "ord-1",
  "version": {
    "$numberInt": "2"
  },
  "command_id": "cmd-2",
  "request_id": "req-2",
  "command_type": "shop.order.Pay",
  "commit_time": {
    "$numberLong": "1760950800000"
  },
  "events": [
    {
      "name": "shop.order.Paid",
      "revision": {
        "$numberInt": "1"
      },
      "body": {
        "amount": {
          "$numberDecimal": "19.50"
        },
        "currency": "USD"
      }
    }
  ],
  "owner_id": "u-owner",
  "space_id": "sp-1",
  "causation": {
    "correlation_id": "corr-1",
    "causation_id": "shop.cart/t1/c-1@1"
  },
  "headers": {
    "app_id": "checkout-web"
  },
  "key_changes": "{\"hold\":\"hold-1\",\"reserved\":[{\"namespace\":\"order-no\",\"digest\":\"67e8350fa8acce40f76b5bd3c154fe87c0410ad8318f44fe815c7012071053b6\"},{\"namespace\":\"sys-lock\",\"digest\":\"97f3bd9cf8152e977f14049658a9bda19ae80d5c1cf39fe6593f1dcc8935cb51\",\"system\":true}],\"released\":[{\"namespace\":\"order-no\",\"digest\":\"3f9dabfc02f925871a769127d7f1c1ed3f1385e34d81bad263cb7eab1e88d447\"}]}",
  "operator": {
    "id": "u-op",
    "tenant_id": "t1",
    "acted_elsewhere": true
  },
  "access": {
    "owner": "u-owner",
    "space": "sp-1",
    "region": "eu",
    "tags": [
      "vip",
      "gold"
    ],
    "empty": null
  },
  "access_key": {
    "owner": "2:t1u-owner",
    "space": "2:t1sp-1",
    "region": "2:t1eu",
    "tags": [
      "2:t1vip",
      "2:t1gold"
    ]
  },
  "access_version": {
    "$numberInt": "2"
  },
  "access_as_of_epoch": {
    "$numberInt": "3"
  },
  "transport": {
    "$binary": {
      "base64": "eyJ0cmFjZSI6eyJ0cmFjZXBhcmVudCI6IjAwLWFiYy0wMSJ9fQ==",
      "subType": "00"
    }
  }
}
```

集合索引：

<!-- sample: backends/mongo/src/test/resources/frozen/mongo-indexes.json#indexes.event_log -->

```json
[
  {
    "key": {
      "partition": 1,
      "aggregate_id": 1,
      "tenant_id": 1,
      "version": 1
    },
    "name": "version_key",
    "unique": true,
    "partialFilterExpression": {
      "version": {
        "$exists": true
      }
    }
  },
  {
    "key": {
      "partition": 1,
      "tenant_id": 1,
      "request_id": 1
    },
    "name": "request_key",
    "unique": true,
    "partialFilterExpression": {
      "request_id": {
        "$exists": true
      }
    }
  },
  {
    "key": {
      "partition": 1,
      "_id": 1
    },
    "name": "shard_key"
  }
]
```

逻辑事件流表之外的字段与索引：

- **`_id`**：插入时由 `partition` 与 `sequence` 打包而成的 64 位整数 `(partition << 51) | sequence`（未在上方字段模板中重复列出）。
- **`partition`、`sequence`**：聚合的日志分区与分区内单调递增的序号（从 `wow_log_partition__<context>` 按 256 个序号一块分配）。
- **`tenant_id`、`aggregate_id`**：展开后的 `ref` 字段（聚合类型由集合名给出）。
- **`owner_id`、`space_id`**：展开后的 `scope` 字段。
- **`causation`、`operator`**：采用蛇形命名的嵌套 BSON 文档（`correlation_id`、`causation_id`；`id`、`tenant_id`、`acted_elsewhere`）。
- **`events`**：嵌套的 `{name, revision, body}` BSON 数组，其中小数使用 BSON `Decimal128`（`$numberDecimal`）保留精确标度。
- **`headers`、`key_changes`**：`headers` 是字符串键值对组成的嵌套 BSON 文档；`key_changes` 是 JSON 字符串。
- **`access_key`**：由 `access` 派生的存储内部租户前缀查询键（`<租户长度>:<租户><值>`，整数前加 `L`、布尔前加 `B`），支撑各属性的稀疏索引 `access_<name>`；从不读回领域记录。
- **`access_as_of_epoch`**：`accessEpoch` 的存储字段名。
- **`transport`**：保存 `{wait, trace}` 不透明 UTF-8 JSON 字节的 BSON `Binary`（`subType: "00"`）。
- **`version_key`、`request_key`、`shard_key`**：`version_key`（`{partition, aggregate_id, tenant_id, version}`，仅在 `version` 存在时唯一）与 `request_key`（`{partition, tenant_id, request_id}`，仅在 `request_id` 存在时唯一）在跳过空洞占位文档的同时保障唯一性；`shard_key`（`{partition: 1, _id: 1}`）把同一分区的事件流与尾随扫描归在同一分片上。

## 状态事件 {#state-event}

状态事件是一次提交，连同提交之后聚合的状态。处理函数在进程内收到它，发布的事件流在 Kafka 上承载它。它的字段是事件流的字段，再加上：

| 字段 | 含义 |
| --- | --- |
| `state` | `{version, schemaFingerprint, state}`：这个版本提交时序列化一次的状态，以及它的 JSON 形状的指纹；指纹后面是计算状态时略过的字段，写法与[快照](#snapshot)相同。聚合发布时不带状态则为 null。 |
| `deleted` | 这次提交之后聚合是否已删除。 |
| `imported` | `migrate-data` 从 9.x 导入、位于上下文切换点及之前的提交为 `true`，其他提交不写这个字段。另一个上下文的 Saga 或反应器会跳过它，因为 9.x 已经对它采取过行动。 |

`events` 的每个元素是 `{name, revision, body}`。事件在提交中的存储位置（从 0 起）不等于它在 `events` 里的次序时，即同一提交里前面的事件已退役，它还带 `index` 记下这个位置，是从 0 起的整数；否则不写 `index`。订阅按存储位置派生请求 ID 与 `invocationKey`，所以别的上下文在退役前后派生的结果相同。各事件的存储位置沿 `events` 严格递增：违反这一点，或 `index` 不是从 0 起的整数的记录无法解码，读者把它的聚合停放。

事件在发布前升级到当前修订号。定时的命令（`wow.schedule.ScheduleSet` 的 `command`）发布时只带它的命令类型的 schema 所声明的内容；节点没有该类型的 schema，或者该类型是 Wow 自己的（`wow.schedule.SetSchedule`、`wow.lifecycle.*`）时，发布为 `null`：事件查询和轨迹也这样作答（[查询](../guide/queries#describe-what-types-cannot)）。发布流的 `headers` 不带客户端的地址和 User-Agent（`remote_ip`、`user_agent`），它们留在请求到达的那个服务里；`app_id` 和宿主的请求事实照常发布。

发布的事件流为聚合类型的每个提交都写一条记录，所以一个聚合在主题上的版本从它的第一条记录起连续，没有空缺。事件全部被聚合退役的提交以空的 `events` 发布：Wow 的订阅略过它，不调用任何处理函数，与上下文自己日志里的同一个提交一样。只设置或取消调度的提交带着它的 `wow.schedule.*` 事件发布，与任何提交里的调度事件一样。主题上缺一个版本，只会是发布方服务的运维跳过了传输 Sink 写不出的提交、Sink 被设为从聚合的头几个提交之后开始，或者主题的保留期清除了聚合的头几个版本。10.0 预发布版写过的状态主题，与每个预发布版的存储一样，要在 10.0 正式版向它发布之前重新创建。

## Kafka 信封 {#kafka-envelope}

Wow 写入 Kafka 的每条消息都是一个信封。

| 部分 | 内容 |
| --- | --- |
| 键 | 聚合引用的文本形式；尚未选定 ID 的创建命令以 `context.aggregate/tenant/(none):<requestId>` 为键。状态事件和命令都指定自己的分区：上下文日志给该聚合的分区，所以无论主题增加多少分区，一个聚合的消息都留在同一个 Kafka 分区里，并保持顺序。回执按键的哈希放置。 |
| 头 | `wow-format`、`wow-kind` 和 `wow-type`：信封的格式、种类和类型，不解析值就能读到。状态事件还带有 `wow-partitions`：发布它的上下文日志的分区数，十进制数字；该记录位于分区 `partitionOf(ref, count)`，即[下文](#commands-on-a-topic)所述的日志哈希。没有该头的状态事件不说明放置：读者把它的聚合作为无法解码的停放。读者遇到不认识的头时忽略它。 |
| 值 | `{format, kind, id, type, payload, transport}`。 |

| `kind` | `id` | `type` | `payload` | 主题 |
| --- | --- | --- | --- | --- |
| `state-event` | 提交 ID `ref@version` | 聚合类型 | 一个[状态事件](#state-event) | `wow.<context>.<aggregate>.state`，除非聚合另行指定 |
| `command` | 命令 ID | 命令类型 | 一条[命令](#commands-on-a-topic) | `wow.<context>.commands` |
| `command-receipt` | 命令 ID | 命令类型 | 一张[回执](#receipts) | 发送方上下文的 `wow.<context>.receipts` |

消费者按 `id` 去重。`transport` 为 null，或者只包含 `wait` 上下文和 `trace` 传播字段。

状态事件在事件流的读者可能应答这个等待、并向它指明的节点（其 `origin`，只含 `service` 和 `node`，不含内部地址）发信号时携带 `wait` 上下文：等待没有过它的 `deadline`，并且它下一跳是发布方之外另一个上下文的订阅的 `HANDLED` 跳，或者没有指明上下文。发布方不读那个上下文的契约，所以不管那个订阅读不读这个事件流，记录都携带这个等待（[已发布的主题](../operate/security#published-topics)）。在发布方上下文里继续或结束的等待（Saga 派生的命令携带它的链的其余部分），或者过了截止时间的等待，不放进记录。`trace` 在观测到 sink 的处理时取它的 trace，否则取日志条目的；两者都没有的记录不带 trace。

一个发布的状态事件：

<!-- sample: core/runtime/src/test/resources/protocols/state-event.json -->

```json
{
  "format": 1,
  "kind": "state-event",
  "id": "bank.account/t1/alice@2",
  "type": "bank.account",
  "payload": {
    "ref": {
      "type": {
        "context": "bank",
        "name": "account"
      },
      "tenantId": "t1",
      "id": "alice"
    },
    "version": 2,
    "commandId": "c-2",
    "requestId": "r-2",
    "commandType": "bank.account.Deposit",
    "commitTime": 1760950800000,
    "events": [
      {
        "name": "bank.account.Deposited",
        "revision": 1,
        "body": {
          "amount": 100
        }
      }
    ],
    "state": {
      "version": 2,
      "schemaFingerprint": "43bfa906ccc015f9",
      "state": {
        "owner": "Alice",
        "balance": 100
      }
    },
    "scope": {
      "ownerId": "u-42",
      "spaceId": null
    },
    "deleted": false,
    "access": null,
    "accessVersion": null,
    "accessEpoch": 0,
    "causation": null,
    "headers": {
      "app_id": "teller-app"
    },
    "operator": {
      "id": "u-42",
      "tenantId": "t1",
      "actedElsewhere": false
    }
  },
  "transport": null
}
```

事件的 `body` 和状态是内嵌的 JSON 对象，而不是转义的字符串，所以消费者可以按路径读取值。

携带事件的拒绝（`reject(code, message, events)`）提交并发布相同的结构，并在 `headers` 中以 `wow.rejection.*` 记录拒绝信息，使消费者能够将其与已受理的命令区分开：

<!-- sample: core/runtime/src/test/resources/protocols/rejection-state-event.json -->

```json
{
  "format": 1,
  "kind": "state-event",
  "id": "bank.account/t1/alice@3",
  "type": "bank.account",
  "payload": {
    "ref": {
      "type": {
        "context": "bank",
        "name": "account"
      },
      "tenantId": "t1",
      "id": "alice"
    },
    "version": 3,
    "commandId": "c-3",
    "requestId": "r-3",
    "commandType": "bank.account.Withdraw",
    "commitTime": 1760950801000,
    "events": [
      {
        "name": "bank.account.WithdrawalRefused",
        "revision": 1,
        "body": {
          "amount": 150
        }
      }
    ],
    "state": {
      "version": 3,
      "schemaFingerprint": "43bfa906ccc015f9",
      "state": {
        "owner": "Alice",
        "balance": 20
      }
    },
    "scope": {
      "ownerId": "u-42",
      "spaceId": null
    },
    "deleted": false,
    "access": null,
    "accessVersion": null,
    "accessEpoch": 0,
    "causation": null,
    "headers": {
      "app_id": "teller-app",
      "wow.rejection.code": "bank.account.insufficient-balance",
      "wow.rejection.message": "The balance is 20.",
      "wow.rejection.extensions": "{\"balance\":20}"
    },
    "operator": {
      "id": "u-42",
      "tenantId": "t1",
      "actedElsewhere": false
    }
  },
  "transport": null
}
```

## 主题上的命令 {#commands-on-a-topic}

发往上下文命令主题的命令，和在服务节点之间转发的命令，线上形式相同：

| 字段 | 含义 |
| --- | --- |
| `type` | 命令类型；接收方按它、依据自己的 Manifest 解码 `body`。 |
| `id`、`requestId` | 命令的 ID 和幂等键。Saga 的命令的请求 ID 由它处理的那次提交推出。 |
| `ref` | 它寻址的聚合。对 ID 即所有者 ID 的聚合，希望保持命令顺序的生产者要在 `ref` 里写明所有者的 ID，因为不带 ID 的命令不与任何其他命令保持顺序。 |
| `body` | 命令的业务数据，按请求体的规则读取：给出命令类型没有的属性会被拒绝（`wow.command.malformed`，`unknown-property`）。重复给出的属性不会被拒绝：信封先被整体读取，保留最后一个值，命令主题的写入方被信任不会写出这种属性，Wow 自己的写入方从不会写出。 |
| `expectedVersion` | 发送方期望聚合所处的版本，或 null。 |
| `scope`、`operator`、`headers`、`causation` | 准入为根命令确定的值；Saga 的命令继承它们。 |
| `replyTo` | 只出现在 Saga 发往另一个上下文的命令上：`{context, subscription, ref, version, committed}`，即要为之发回执的那次 Saga 提交；`committed` 要求成功时也发回执。目标照它所说的位置、为它指明的执行和聚合写回执，内容就是主题写入方写下的那样（[限制命令主题](../operate/security#restrict-the-command-topics)）。指不出执行的 `replyTo`（`context` 或 `subscription` 为空白，`context` 含 `.`、`:` 或 `%`，`version` 小于 1）使记录无法解码，记录让它的聚合停放，命令不被决定（[读取其他上下文的事件流](../operate/kafka#reading-other-contexts-streams)）；带这种 `replyTo` 的转发按格式错误拒绝。 |
| `caller` | 不是由提交派生的命令的发送方，即准入解析出的调用方：`{tenantId, scope, subject, crossScope, attributes, service, tenantLevel}`，`tenantLevel` 表示解析器是否说明它够得着整个租户（缺省为 false），目标的访问策略比较其中的声明（包括 `roles`、`app` 与 `credentialKind` 等标准属性），从不包含凭据或请求头。带 `causation` 的命令没有它。在访问策略下，两者都没有的命令被拒绝。目标的接收端按它自己的租户策略和保留目标准入带有它的命令，就像它的端口准入这个调用方一样，不论谁写入，生产者也一样：调用方不能指名的目标、类型不接受的租户、别的租户的调用方发往平台租户、指名了别的租户的 `ref`、框架保留的主体都被拒绝。只有带 `relayed` 标记的记录才询问它的命令授权器（见下）。没有 `target` 的命令按写入的 `caller` 准入，所以生产者写的调用方，它的跨作用域能力不再检查。它从不记入日志。 |
| `actingTenant` | 发送方代行的租户：请求没有指名租户时是调用方的；saga 的命令是执行的租户；定时器的命令是设定计划的聚合的租户。目标根据它和 `ref` 所写的租户决定命令的租户：`ref` 在代行租户里时不算指名，所以目标固定了租户的类型会落在那个租户。发送方没有说明时为 null（请求指名了租户，或生产者的命令），此时 `ref` 的租户算作指名。 |
| `target` | 另一个服务转发的调用方请求所指名的目标，照请求所写：`{tenantId, scope}`，请求没有指名的部分为 null。此时 `caller` 是转发节点认证的调用方，没有移到它行事的地方；目标服务按它自己的固定租户和保留目标准入命令，就像它的端口准入这个调用方一样，并按 `relayed` 所说为它授权。其他命令都为 null。`tenantId` 为空白的目标使记录无法解码，记录让它的聚合停放（[读取其他上下文的事件流](../operate/kafka#reading-other-contexts-streams)）。 |
| `relayed` | 是否由转发节点为调用方请求写入，只有那个节点的转发会设置它：目标的接收端对这样的内部命令（`@InternalCommand`）记录，按它没有的命令类型回答，即 `wow.command.unhandled`，在读取命令体之前按 `type` 判定：这是命令主题上对应它的公开端口对没有路由的路径给出的 `404`。对其他命令，它在准入调用方之后、读取命令体之前询问它自己的命令授权器：调用方照 `caller` 所写，并被告知是调用服务为之担保的（`CommandAction.vouched`，打开 `wow.cosec.authorizer.enabled` 时 CoSec 的授权器拒绝这样的调用方），所在的租户和作用域是它的准入决定的；拒绝以授权器自己的码和文字回答。生产者设置它时也这样处理，但调用方是以自己身份行事的服务（`caller.service = true`）的记录除外：没有转发节点会写出这样的记录，它以 `wow.command.malformed` 拒绝；没有它的记录，或不带 `caller` 的记录，在那里不授权。携带其他服务身份（`caller.service = true`，非提供服务自己的 `service:<name>`）的非转发记录，改为在读取命令体之前按提供服务的 `wow.callers.<service>.commands` 检查，未允许的命令（包括 `@InternalCommand` 与未列出的 `wow.*` 系统命令）以 `wow.call.command-forbidden` 拒绝，与内部端口一致。授权器出错时没有给出答复，既不算拒绝，也不算放行：命令留在主题上再次尝试，和接收端 `wow.commands` 的任何技术失败一样。存储不可用时，分区暂停，不停放任何东西，等其中一条命令成功后继续；存储繁忙时，命令退避后再试；其他失败，以及超过订阅超时的一次尝试，在预算内重试，之后把聚合停放到失败台账，在那里可以重试或跳过这条命令，它之后的命令排在它后面等待。命令被停放后，对它的等待以 `FAILED`、`wow.subscription.parked` 结束，或在那之前到达自己的截止时间；计划止于 `ACCEPTED` 的请求两者都看不到。服务自己的记录（按主题路由的命令、saga 的、账本的）不论带什么调用方都为 `false`，生产者省略时也为 `false`。为 `null` 时记录无法解码，让它的聚合停放（[读取其他上下文的事件流](../operate/kafka#reading-other-contexts-streams)）。 |
| `assigned` | 是否由准入为一个没有指定 ID 的创建命令选定了 ID：同一请求的另一次尝试可能拿到了另一个 ID，所以在另一个聚合上找到这个请求已提交时，回答它是这个请求的创建，而不是在那里复用了请求 ID（`wow.command.request-id-reused`）。只有准入会设置它，调用方发送的内容都不会。生产者设置了它时，对一个已在另一个聚合上提交的请求，只有调用方能触及那个聚合，才以那次提交回答，与每次重试相同。其他命令以及生产者省略时为 `false`。`null` 使记录无法解码，会停放它的聚合（[读取其他上下文的流](../operate/kafka#reading-other-contexts-streams)）。 |
| `decidedAt` | 命令按这个时间决定并提交，不用决定它的节点的时钟。只有带 `now` 手动运行的任务或定时器，Wow 才在它的命令上写它（[按需立即运行任务或定时器](../guide/scheduling#run-on-demand)）；其他命令不带这个属性。`relayed` 的记录上的它被忽略。 |

主题的分区就是目标上下文的日志分配给 `ref` 的那个分区，所以主题的分区数与那份日志相同。不是 Wow 节点的生产者要在记录上自己设置分区，因为 Kafka 自带的分区器会选另一个；哈希算法、常量与跨语言黄金测试向量见[分区](#partitioning)。这个哈希是日志存储格式的一部分，各版本之间不会改变。等待计划不随命令传递；未结束的等待的等待上下文放在 `transport` 里：

<!-- sample: core/runtime/src/test/resources/protocols/command.json -->

```json
{
  "format": 1,
  "kind": "command",
  "id": "c-3",
  "type": "bank.account.Withdraw",
  "payload": {
    "type": "bank.account.Withdraw",
    "id": "c-3",
    "requestId": "wow:b3281c3c-75c1-38a4-8549-5990c7fa0812",
    "ref": {
      "type": {
        "context": "bank",
        "name": "account"
      },
      "tenantId": "t1",
      "id": "alice"
    },
    "body": {
      "amount": 30
    },
    "expectedVersion": null,
    "scope": {
      "ownerId": null,
      "spaceId": null
    },
    "headers": {},
    "causation": {
      "correlationId": "c-1",
      "causationId": "bank.transfer/t1/tr-9@1"
    },
    "operator": {
      "id": "u-42",
      "tenantId": "t1",
      "actedElsewhere": false
    },
    "replyTo": {
      "context": "bank",
      "subscription": "TransferSaga.onRequested",
      "ref": {
        "type": {
          "context": "bank",
          "name": "transfer"
        },
        "tenantId": "t1",
        "id": "tr-9"
      },
      "version": 1,
      "committed": false
    },
    "caller": null,
    "actingTenant": null,
    "target": null,
    "relayed": false,
    "assigned": false
  },
  "transport": {
    "wait": {
      "waitId": "w-7",
      "origin": {
        "node": "bank-1",
        "service": "bank-service"
      },
      "remaining": [
        {
          "stage": "handled",
          "context": "bank",
          "subscription": "wow.snapshot"
        }
      ],
      "deadline": 1760950810000
    }
  }
}
```

等待上下文只写明命令来自的服务名和节点 ID（`origin`：仅 `service` 与 `node`，从不携带内部 `host:port` 地址）、还要到达的跳，以及绝对截止时间。发信号的节点在自己这一侧把 `(service, node)` 解析为内部 `host:port` 地址——同一服务内从活着的租约成员解析，跨服务经对端发现（支持时直接用 `wow-node` 元数据，否则向来源服务的种子节点请求 `GET /wow/internal/members`）解析——并在连接前校验解析出的地址只是主机与端口（DNS 名、IPv4 字面量或放在方括号里的 IPv6 字面量，加上 1 到 65535 的端口，不带路径、查询、片段、用户信息或协议）。来源无法解析或解析不出有效主机与端口时，信号干净丢弃，等待方在截止时间结束。

## 回执 {#receipts}

跨上下文命令的目标在确认这条命令之前，把回执写进发送方上下文的回执主题。回执以 Saga 处理的那次提交的引用为键，所以一个 Saga 聚合的回执保持顺序；回执的 `id` 就是命令的 ID。不带事件的拒绝不往日志写任何东西，所以目标在写出回执之后、检查点越过这条命令之前停止时，会再次读到这条命令并再次发送回执，`id` 相同；该聚合在主题上的下一条命令一直在等这个检查点，所以这条命令再次按它被拒时的状态决定，除非此间有提交经其他途径到达该聚合（端口上对未经主题路由的类型的请求、进程内派生的命令、来自另一个节点的转发），这类提交不受约束：此时它按看到的状态决定。携带事件的拒绝会在发送回执之前把这些事件提交到日志（[携带事件的拒绝](../guide/rejections#reject-with-events)），因此崩溃重放时会发现该请求 ID 已提交并直接回答已记录的拒绝。

| 回执 | 载荷 |
| --- | --- |
| 拒绝 | `{commandId, commandType, ref, error, causation, executionId, operator, scope, headers, version}`，不含命令体；`version` 是拒绝的事件到达的版本，否则是决策所见的版本，创建命令或在任何决策前被拒绝的命令为 `null` |
| 成功（应要求时） | `{commandId, commandType, ref, version, result, causation, executionId, operator, scope, headers}`，其中 `result` 是 `COMMITTED` 那一跳的[命令结果](#command-result)，不含状态 |

`executionId` 是 `{context, subscription, ref, version}`：命令所来自的那次 Saga 处理函数调用，其订阅按所在上下文命名。`headers` 只包含会传播的请求事实。

回执不签名。指明其主体的内容来自命令的记录（`id`、`type`、作为 `executionId` 的 `replyTo`、`causation`、`operator`、`scope`、`headers`）；只有结果是目标的（`error` 或 `result`、`version`，以及决策后的 `ref`）。所以接收方上下文分不清这是它的 Saga 发出的命令的回执，还是它从未发出的命令的回执，来一条就交给它的 Saga 一条，每个 `id` 和种类一次：先被读到的、用了真实命令 `id` 的回执，会让真正的那条被当作它的副本丢弃。谁能写命令主题和回执主题，划定了一条回执能说什么（[限制命令主题](../operate/security#restrict-the-command-topics)）。目标在代理仍应答它时写不了的回执（主题缺失、拒绝目标写入，或某个分区不接受写入），会让命令停放在目标的接收处（[Kafka](../operate/kafka#topics)）。

<!-- sample: core/runtime/src/test/resources/protocols/command-receipt.json -->

```json
{
  "format": 1,
  "kind": "command-receipt",
  "id": "c-3",
  "type": "bank.account.Withdraw",
  "payload": {
    "commandId": "c-3",
    "commandType": "bank.account.Withdraw",
    "ref": {
      "type": {
        "context": "bank",
        "name": "account"
      },
      "tenantId": "t1",
      "id": "alice"
    },
    "error": {
      "code": "bank.account.insufficient-balance",
      "message": "The balance is 20.",
      "violations": [],
      "extensions": {}
    },
    "causation": {
      "correlationId": "c-1",
      "causationId": "bank.transfer/t1/tr-9@1"
    },
    "executionId": {
      "context": "bank",
      "subscription": "TransferSaga.onRequested",
      "ref": {
        "type": {
          "context": "bank",
          "name": "transfer"
        },
        "tenantId": "t1",
        "id": "tr-9"
      },
      "version": 1
    },
    "operator": {
      "id": "u-42",
      "tenantId": "t1",
      "actedElsewhere": false
    },
    "scope": {
      "ownerId": "u-42",
      "spaceId": null
    },
    "headers": {},
    "version": 4
  },
  "transport": null
}
```

## 命令结果 {#command-result}

在内核之外，命令的结果到处都用同一个结构报告：HTTP 响应、服务端推送事件流的每个事件、等待信号、回执和客户端。

| 字段 | 含义 |
| --- | --- |
| `format` | 结构的格式版本。 |
| `commandId`、`requestId`、`correlationId` | 命令、它的幂等键，以及它所在链的根。 |
| `ref` | 聚合。 |
| `hop` | 这个结果报告的是等待计划的哪一跳。 |
| `function` | 由谁产生：`{kind, context, processor, name}`。`kind` 是 `command`、`project`、`react`、`saga` 或 `system`，最后一种是 Wow 的内置订阅；对命令，`processor` 和 `name` 是聚合和命令；对订阅，是它的处理器和函数（内置的 `wow.snapshot` 为 `wow` 和 `snapshot`）。 |
| `status` | `succeeded`、`rejected` 或 `failed`。 |
| `version` | 提交之后聚合的版本；什么都没追加时不变。 |
| `duplicate` | 这个请求已经提交过，没有再次决定。 |
| `error` | 用于 `rejected` 和 `failed`：`{code, message, violations, extensions}`，每个 violation 是 `{path, code, message}`。 |
| `results` | 决定函数返回的额外结果；只在第一次提交时出现，重复时绝不出现。 |
| `derived` | 用于 Saga 那一跳：它为这次提交发出的命令的 ID。 |
| `signalTime` | 结果产生的时间。 |
| `transformedFrom` | 准入时转换器改写了命令时：原命令的 `{command, aggregateId}`。 |
| `chainEnded`、`pending` | 因为 Saga 没有再发命令，等待在最后一跳之前结束：`chainEnded` 为 true，`pending` 按顺序列出没有到达的跳。 |

内核的结局在 `committed` 上怎样映射到结果：

| 结局 | `status` | 说明 |
| --- | --- | --- |
| 已提交 | `succeeded` | `version` 是新版本；`results` 即决定函数返回的结果 |
| 早已提交 | `succeeded` | `duplicate` 为 true；没有 `results` |
| 无变化 | `succeeded` | `version` 不变 |
| 被拒绝 | `rejected` | `error.code` 是拒绝的错误码；`version` 是拒绝的事件到达的版本，否则是决策所见的版本，创建命令为 null；重试时 `duplicate` 为 true |
| 争用 | `failed` | `wow.command.contended`；用同一请求 ID 重试 |
| 未知 | `failed` | `wow.command.unknown`；用同一请求 ID 重试，它不可能提交两次 |
| 等待超时 | `failed` | `wow.wait.timeout`；等待者不再等待，并不表示命令失败 |
| 决策超时 | `failed` | `wow.command.decide-timeout`；决策没有按时完成，什么都没有提交；用同一请求 ID 重试 |
| 历史不完整 | `failed` | `wow.aggregate.history-incomplete`；日志缺失某个版本或同一版本存在多条；什么都没有提交，在日志恢复之前重试同样失败 |

在 HTTP 上，成功的命令以 200 返回结果。拒绝或失败返回 `application/problem+json`（RFC 9457）：`type` 设为 `urn:wow:error:<code>`，扩展成员 `code`、`retry`、`violations` 和 `version`（problem 所回答的聚合版本：拒绝的版本，或低于最小版本的状态读取时的当前版本；扩展不会占用这个名字），整个结果放在 `result` 下，所以客户端无论哪种情况都只解析一种形状。带 `Accept: text/event-stream` 时，每个结果是一个事件，最后一个之后关闭流。

## 等待信号 {#wait-signal}

完成的那一跳直接向命令来自的节点的内部端口发送信号。信号带着这一跳的结果：

<!-- sample: core/runtime/src/test/resources/protocols/wait-signal.json -->

```json
{
  "format": 1,
  "waitId": "w-7",
  "result": {
    "format": 1,
    "commandId": "c-2",
    "requestId": "r-2",
    "correlationId": "c-2",
    "ref": {
      "type": {
        "context": "bank",
        "name": "account"
      },
      "tenantId": "t1",
      "id": "alice"
    },
    "hop": {
      "stage": "handled",
      "context": "bank",
      "subscription": "wow.snapshot"
    },
    "function": {
      "kind": "system",
      "context": "bank",
      "processor": "wow",
      "name": "snapshot"
    },
    "status": "succeeded",
    "version": 2,
    "duplicate": false,
    "error": null,
    "results": {},
    "derived": [],
    "signalTime": 1760950800042,
    "transformedFrom": null,
    "chainEnded": false,
    "pending": []
  }
}
```

一个节点可以把发往同一节点的几个信号放在一个 JSON 数组里发送。接收节点按等待 ID、跳、命令，以及产生结果的函数（它的上下文和订阅）来对信号去重。`ACCEPTED` 上的拒绝，是命令主题的读取方在任何聚合裁决之前就拒绝了命令，它不算等待已到的 `ACCEPTED` 的重复，会结束等待。请求体不是信号、或含有它不读的格式的信号时，它回 400；大于其内部端口所接受的（`spring.http.codecs.max-in-memory-size`）时回 413：发送方把以畸形被拒的一批逐条重发，把过大被拒的一批对半拆开重发，于是节点收不了的信号只让它自己落空。

## 集群通道 {#cluster-channel}

一个服务的节点在各自的内部端口上互相转发命令，在 `Wow-Service` 请求头里声明自己的服务。节点只接受本服务节点发来的转发：没有这个请求头时返回 401 `wow.auth.unauthenticated`，来自另一个服务时返回 403 `wow.auth.forbidden`。

| 消息 | 字段 |
| --- | --- |
| 转发 | `{format, command, transport, deadline}`：线上形式的[命令](#commands-on-a-topic)、传输段（未结束的等待的等待上下文与追踪传播字段，两者都没有时为 null）和绝对截止时间。 |
| 回复 | `{format, result, reached, refused}`：要么是属主在 `COMMITTED` 上的 `result`，以及它当即 `reached` 的后续各跳；要么是属主无法把命令体读作这个命令类型时，在 `ACCEPTED` 上的 `result`（`wow.command.malformed`）；要么是 `refused`，取值为 `not-owner`、`expired`、`unknown-type`、`too-large`、`unknown-format`（转发或它所带的格式是节点不读的）与 `malformed`（节点无法把请求体读作转发）之一。 |
| 停放通知 | `{format, subscription, ref, partition}`：停放了聚合的节点告诉分区的属主，属主随即扣住这个聚合之后的条目。通知丢失时，属主在下一次扫描失败台账时发现这个停放条目。 |
| 成员 | `{format, service, members}`：`GET /wow/internal/members` 的应答，列出本节点所知 `service` 的活跃节点，每条为 `{node, address}`（节点 ID 与内部 `host:port` 地址），让另一个服务的节点据此解析等待的 `origin`，不在存储行或发布记录里携带内部地址。 |

节点对它不执行的每个转发都以拒绝应答，从不回 400，于是发送方确知它没有执行。在期限之前被拒绝的转发由发送节点自己执行；在期限之后被拒绝的，不再执行。发送方读不懂格式的回复，与没有回复一样，结果对它是未知的。已经发出、在期限及其后 2 秒内没有得到回复的转发，发送方也不执行：发送方回答结果未知，调用方用同一个请求 ID 重试。

## 服务间调用（`Wow-Call`） {#wow-call}

服务对另一个服务的同步调用在 `Wow-Call` 请求头里携带它所代表的根命令：一个结构的 JSON 经无填充 base64url 编码后的文本。边缘层只接受来自服务身份的这个请求头，来自其他调用方一律拒绝。

| 字段 | 含义 |
| --- | --- |
| `format` | 结构的格式版本。 |
| `commandId` | 这次调用的命令 ID。 |
| `tenantId`、`ownerId`、`spaceId` | 根命令的租户、所有者与空间（设置 `request` 时为调用方自己的）。 |
| `causation` | 服务自己的调用（Saga 的调用或服务以自身身份发起的调用）的因果链（`{correlationId, causationId}`）；设置 `request` 时为 null。 |
| `operator` | 这次调用以谁的名义行事；没有时为 null。 |
| `wait` | 跟随调用方 Saga 的等待上下文：`{waitId, origin, remaining, deadline}`，其中 `origin` 为 `{node, service}`（从不含内部地址）；没有时为 null。 |
| `facts` | 随根请求传播的请求事实（例如 `app_id`）。 |
| `actingTenant` | 调用方 Saga 的执行所代行的租户，目标据此决定其聚合的租户；未给出时为 null（此时 `tenantId` 算作指名）。 |
| `request` | 服务代表调用方发起调用时（服务模式的 `wow-client`）携带，此时 `causation` 为 null：`{crossScope, target, frameworkRequestId, tenantLevel}`。`tenantLevel` 表示这个没有所有者的调用方够得着整个租户；缺省为 false，根带有所有者时出现它视为格式错误。`target` 为 null 或 `{tenantId, ownerId, spaceId}`；`frameworkRequestId` 标明请求 ID 由框架派生（`wow:`）。同时带有 `causation` 与 `request`，或两者都没有，均视为格式错误。 |

## 快照 {#snapshot}

快照是一个聚合的最新状态及其元数据，按快照存储保存的样子：

| 字段 | 含义 |
| --- | --- |
| `ref`、`version` | 聚合，以及并入状态的最后一次提交的版本。 |
| `state` | 序列化的状态。 |
| `schemaFingerprint` | 状态的 JSON 形状的指纹，16 个十六进制字符，与状态视图的相同。计算状态的节点如果略过了事件里它的类不认识的字段，后面接着它们的名字：`7c1f0a9be2d45386 without OrderPlaced:com.shop.OrderPlaced.discount`，即事件、缺这个字段的类和字段，按名字排序，以逗号加空格分隔；超过 128 个时写 `without *`。这三部分里的 `%`、`:`、`,`、`*`、空格、制表符和换行，都写成 `%` 加两位大写十六进制数（逗号是 `%2C`）；字段里的 `.` 也这样写，所以最后一个 `.` 之前是类。只有自己也略过其中每一个字段的节点，才从这样的状态开始（[旧节点怎样对待新字段](../guide/event-evolution#what-an-older-node-does-with-a-new-field)）。 |
| `stateRevision` | 写入快照时聚合的状态修订号。修订号较低的快照绝不替换修订号较高的快照。 |
| `epoch` | 写入快照时所属快照表认领的纪元（尚未认领时为 `0`）。重建会扫过所有 `epoch` 不等于当前表认领纪元的行。 |
| `staleVersion` | 存储层在保存未能覆盖该行或写入了不完整快照时设置的只读过时标记；干净时为 null。重建在重写至不低于该版本时将其清除。 |
| `scope`、`access`、`deleted` | 截至最后一次提交，聚合的所有者和空间、声明的访问属性和删除标记。 |
| `firstEventTime`、`lastEventTime` | 它第一次和最后一次提交的时间。 |
| `operator`、`firstOperator` | 它最后一次和第一次提交的操作人。 |
| `schedules` | 它保持的定时，每条规则按它的键。 |

`snapshot` 查询模型把它们作为系统字段读取，并展开为：`tenantId`、`aggregateId`、`version`、`ownerId`、`spaceId`、`deleted`、`access`、`firstEventTime`、`lastEventTime`、`operator`、`firstOperator`、`schedules` 和 `state`；`schemaFingerprint`、`stateRevision`、`epoch` 和 `staleVersion` 不在其中。

## 分区 {#partitioning}

分区哈希是存储与线上格式的一部分（`me.ahoo.wow.spi.log.Partitioner`）：每个节点、第三方存储后端与非 JVM 生产者都必须对同一键算出完全相同的槽位和分区，各版本之间不会改变。

- **键文本**：各字段按原始 UTF-8 拼接，不做 `AggregateRef` 的百分号转义：
  - 聚合分区：`context.aggregate/tenant/id`
  - 请求分区（无指定 ID 的创建与请求查询）：`context.aggregate/tenant?requestId`
- **哈希与混合**：对键的 UTF-8 字节序列计算 64 位无符号 FNV-1a（偏移基数 `0xcbf29ce484222325`，质数 `0x100000001b3`，64 位回绕乘法），再以 MurmurHash3 的 64 位混合函数 `fmix64` 收尾（`h ^= h >>> 33; h *= 0xff51afd7ed558ccd; h ^= h >>> 33; h *= 0xc4ceb9fe1a85ec53; h ^= h >>> 33`，逻辑右移与 64 位回绕乘法）。
- **槽位与分区**：`slot = h & 4095`（共 `4096` 个固定槽位；JVM 上的 `Math.floorMod(signedH, 4096)` 与无符号 `unsignedH & 0xFFF` 逐位等价），`partition = slot % partitions`（等价于 `h & (partitions - 1)`）。合法分区数是整除 `4096` 的 2 的幂（`1, 2, 4, …, 4096`），因此分区数翻倍时，每个分区 `p` 只拆分为 `p` 和 `p + P`。

非 JVM 实现（如 Rust、Go 或 TypeScript 存储后端与生产者）可直接用 `PartitionerTest` 锁定的黄金测试向量做逐位一致性校验：

<!-- sample: core/spi/src/test/resources/protocols/partitioner-golden.json -->

```json
{
  "slots": 4096,
  "fnv1a64": {
    "offsetBasis": "0xcbf29ce484222325",
    "prime": "0x100000001b3"
  },
  "fmix64": {
    "shift": 33,
    "mul1": "0xff51afd7ed558ccd",
    "mul2": "0xc4ceb9fe1a85ec53"
  },
  "raw": [
    {
      "text": "",
      "fnv1a64": "0xcbf29ce484222325",
      "mixed": "0xefd01f60ba992926",
      "slot": 2342
    },
    {
      "text": "a",
      "fnv1a64": "0xaf63dc4c8601ec8c",
      "mixed": "0x82a2a958a9bece5b",
      "slot": 3675
    },
    {
      "text": "foobar",
      "fnv1a64": "0x85944171f73967e8",
      "mixed": "0x2c22194922d1672b",
      "slot": 1835
    },
    {
      "text": "example.cart//id-1",
      "fnv1a64": "0xe7bca5c568bf6ac2",
      "mixed": "0x35a109321e04e2fb",
      "slot": 763
    }
  ],
  "aggregates": [
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "tenant",
      "id": "id-1",
      "key": "example.cart/tenant/id-1",
      "fnv1a64": "0x122c4afdb049964a",
      "mixed": "0x94f3d1e6861f2146",
      "slot": 326,
      "p2": 0,
      "p8": 6,
      "p32": 6,
      "p64": 6
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "(0)",
      "id": "id-1",
      "key": "example.cart/(0)/id-1",
      "fnv1a64": "0x289c94d0553c790f",
      "mixed": "0xe68a3c07bde91e0a",
      "slot": 3594,
      "p2": 0,
      "p8": 2,
      "p32": 10,
      "p64": 10
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "a/b",
      "id": "c",
      "key": "example.cart/a/b/c",
      "fnv1a64": "0x4ec56e178ea5f164",
      "mixed": "0xdd0dda8d0ef75f05",
      "slot": 3845,
      "p2": 1,
      "p8": 5,
      "p32": 5,
      "p64": 5
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "a",
      "id": "b/c",
      "key": "example.cart/a/b/c",
      "fnv1a64": "0x4ec56e178ea5f164",
      "mixed": "0xdd0dda8d0ef75f05",
      "slot": 3845,
      "p2": 1,
      "p8": 5,
      "p32": 5,
      "p64": 5
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "t",
      "id": "50%",
      "key": "example.cart/t/50%",
      "fnv1a64": "0x132af664d9eb7263",
      "mixed": "0x435135f5355ca39c",
      "slot": 924,
      "p2": 0,
      "p8": 4,
      "p32": 28,
      "p64": 28
    },
    {
      "context": "c",
      "aggregate": "a",
      "tenant": "t",
      "id": "a",
      "key": "c.a/t/a",
      "fnv1a64": "0x75dcd9efe7acd8b8",
      "mixed": "0x8fc00521779e0de9",
      "slot": 3561,
      "p2": 1,
      "p8": 1,
      "p32": 9,
      "p64": 41
    },
    {
      "context": "c",
      "aggregate": "a",
      "tenant": "t",
      "id": "A",
      "key": "c.a/t/A",
      "fnv1a64": "0x75dcb9efe7aca258",
      "mixed": "0x3e83f2eac8c53fbe",
      "slot": 4030,
      "p2": 0,
      "p8": 6,
      "p32": 30,
      "p64": 62
    },
    {
      "context": "shop",
      "aggregate": "order",
      "tenant": "café",
      "id": "straße",
      "key": "shop.order/café/straße",
      "fnv1a64": "0xd5b617a84304296a",
      "mixed": "0x610dc3d2350729cb",
      "slot": 2507,
      "p2": 1,
      "p8": 3,
      "p32": 11,
      "p64": 11
    },
    {
      "context": "shop",
      "aggregate": "order",
      "tenant": "租户",
      "id": "订单-1",
      "key": "shop.order/租户/订单-1",
      "fnv1a64": "0x7a6af700141ed6d0",
      "mixed": "0xdc05b62acf7d4a89",
      "slot": 2697,
      "p2": 1,
      "p8": 1,
      "p32": 9,
      "p64": 9
    },
    {
      "context": "shop",
      "aggregate": "order",
      "tenant": "tenant",
      "id": "😀-1",
      "key": "shop.order/tenant/😀-1",
      "fnv1a64": "0x088c94e9de146d22",
      "mixed": "0x53f9711db74cc3f2",
      "slot": 1010,
      "p2": 0,
      "p8": 2,
      "p32": 18,
      "p64": 50
    }
  ],
  "requests": [
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "tenant",
      "requestId": "request-1",
      "key": "example.cart/tenant?request-1",
      "fnv1a64": "0xf761ee974949543c",
      "mixed": "0xc2adafe9bbc998ab",
      "slot": 2219,
      "p2": 1,
      "p8": 3,
      "p32": 11,
      "p64": 43
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "tenant",
      "requestId": "request-2",
      "key": "example.cart/tenant?request-2",
      "fnv1a64": "0xf761f19749495955",
      "mixed": "0x3dfd1868cbfe63e2",
      "slot": 994,
      "p2": 0,
      "p8": 2,
      "p32": 2,
      "p64": 34
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "other",
      "requestId": "request-1",
      "key": "example.cart/other?request-1",
      "fnv1a64": "0xaabbf91580855a12",
      "mixed": "0x35f45192212fec81",
      "slot": 3201,
      "p2": 1,
      "p8": 1,
      "p32": 1,
      "p64": 1
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "(0)",
      "requestId": "request-1",
      "key": "example.cart/(0)?request-1",
      "fnv1a64": "0x767a27320458364b",
      "mixed": "0x2b2b2b6da06b3069",
      "slot": 105,
      "p2": 1,
      "p8": 1,
      "p32": 9,
      "p64": 41
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "",
      "requestId": "request-1",
      "key": "example.cart/?request-1",
      "fnv1a64": "0x1dc7bc85267a7c54",
      "mixed": "0x01c09d057f1ef568",
      "slot": 1384,
      "p2": 0,
      "p8": 0,
      "p32": 8,
      "p64": 40
    },
    {
      "context": "shop",
      "aggregate": "order",
      "tenant": "租户",
      "requestId": "请求-1",
      "key": "shop.order/租户?请求-1",
      "fnv1a64": "0xd514417337a2f7fe",
      "mixed": "0xdff4d98dc266024f",
      "slot": 591,
      "p2": 1,
      "p8": 7,
      "p32": 15,
      "p64": 15
    },
    {
      "context": "shop",
      "aggregate": "order",
      "tenant": "tenant",
      "requestId": "😀-req",
      "key": "shop.order/tenant?😀-req",
      "fnv1a64": "0x6f50da9469a1f06d",
      "mixed": "0x75a79c00672e89aa",
      "slot": 2474,
      "p2": 0,
      "p8": 2,
      "p32": 10,
      "p64": 42
    }
  ]
}
```

## 格式版本 {#format-versions}

带格式版本的结构有：日志条目的事实和传输段、快照记录、状态事件、命令的线上形式、命令结果、等待信号、Kafka 信封、集群通道的消息，以及服务同步调用所带的调用（`Wow-Call`）。

- 日志和快照存储按表记录格式版本。线上的每条消息都带着自己的格式版本 `format`。
- **读者不读的格式一律拒绝**，绝不当作自己的格式去读：节点拒绝另一格式的转发（`unknown-format`），对另一格式的信号、或结果为另一格式的信号回 400，对另一格式的 `Wow-Call` 回 400 `wow.command.malformed`；发送方把另一格式的转发回复读作结果未知；Kotlin 和 TypeScript 客户端都把另一格式的 `CommandResult` 读作 `wow.command.unknown`（可用同一请求 ID 安全重试），并丢弃 problem 中内嵌的不可读 `result`。每一处都只是比较读者已经读出的一个数。
- **增加不算格式变化。** 新增一个带默认值的可选字段，格式版本不变。读者忽略不认识的字段，缺失的字段填上默认值；写者绝不把带默认值的成员写成 `null`。删除或改变含义分两个次版本（先读者，下一个次版本再写者）；转发的拒绝始终表示“未执行”；内部路由与 `Wow-` 请求头名在 10.x 内只增不删（内部端口与服务间调用路由忽略不认识的 `Wow-` 请求头）。在 PostgreSQL 上，这样的字段是格式内新增的列（`ALTER TABLE … ADD COLUMN IF NOT EXISTS`；10.0 没有这样的列，它的每一列都在所属表的 `CREATE TABLE` 里）：`ddl: auto` 会把它加到此前建好的表上，`validate` 会拒绝缺少它的表，并指出该语句。
- **较新的写者新增的值**：结果的状态、一跳的阶段或函数的种类，节点在任何地方读到都当作 `UNKNOWN`：日志条目的传输段、主题的信封、集群通道、对端服务的 `Wow-Call`。节点绝不把未知的结果状态当作成功或业务拒绝（各运行时源按 `wow.command.unknown` 以同一请求 ID 重试，HTTP 与进程内应答同两种客户端一样答 503 `wow.command.unknown`：用同一请求 ID 再次发送是安全的）；未知的等待跳阶段会被丢弃，于是等待新阶段的请求在所有节点都认识它之前安全超时，绝不给出错答案。服务器仍拒绝客户端请求中不认识的值，对端读对不认识的查询成员、参数或 `Wow-Reveal` 值按闭失败（400）拒绝。
- **每个节点先能读、才有节点写的值**：定时规则的种类（`at`、`after`、`cron`）、cron 规则的 `misfire` 和定时器的状态没有 `UNKNOWN`，因为读不懂其中之一的节点既加载不了这个定时所属的聚合，也结算不了它的定时器。新的取值因此分两步加入：节点第一次能读它的那个次版本，还不让应用写它（Kotlin 源码不能指名这个 `misfire` 取值，`wow.schedules.<name>.misfire` 在启动时拒绝它），下一个次版本才放开。所以相邻的两个次版本并存，以及回退一个次版本，都读得了任何一方写下的值。定时器存储成批读取时还会跳过读不懂规则的行，按键单独读取时则指出这个值。
- **在同一主版本内**，新字段先由一个次版本开始读取，下一个次版本才开始写入，所以滚动升级期间相邻的两个次版本可以并存。
- **旧读者读不了的变化**要等下一个主版本，由它的迁移工具转换数据。

读者拒绝 `format` 不认识的信封，也拒绝 `kind` 不认识的信封。
