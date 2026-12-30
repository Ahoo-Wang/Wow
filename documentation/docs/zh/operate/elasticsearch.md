---
title: Elasticsearch
description: 在 Elasticsearch 上保存服务的快照，作为供查询的副本或聚合唯一的快照存储，并通过 Sink 检索它的事件，而它的日志仍保存在 PostgreSQL 或 MongoDB 上。
---

# Elasticsearch

Elasticsearch 为聚合快照与事件流提供全文搜索（`@QueryText`）与高维聚合分析，**无需双写，也绝不危及事实来源**：事件日志始终保存在 PostgreSQL 或 MongoDB 中，内置的快照与事件 Sink 异步流式同步数据（GCP C3 实测在 **8,000/s** 下保持 **0 积压**），并完整继承访问策略与脱敏规则。索引随时可从日志在线重建。模块为 `wow-elasticsearch`。

Wow 针对 Elasticsearch 9.5.6 测试。Elasticsearch Java 客户端的版本由 Spring Boot 管理（Spring Boot 4.2 下是 9.5），它只保证对同等或更高小版本的服务端（[客户端的兼容规则](https://github.com/elastic/elasticsearch-java#compatibility)），所以服务端请用 9.5 或之后的 9.x；Wow 启动时会探测一次服务端版本，低于 9.5 时记录一条告警（不拒绝启动；见[最低支持环境](./upgrades#minimum-supported-environment)）。

## `elasticsearch` 类型的存储 {#a-store-of-type-elasticsearch}

`elasticsearch` 类型的存储基于应用的底层 `Rest5Client` 打开，这个客户端由 Spring Boot 的 Elasticsearch 支持配置。在日志的存储旁边为它命名，并让某个聚合的查询指向它，这个存储就为该聚合的快照查询保存一份快照副本：

<!-- sample: fragment -->

```yaml
wow:
  stores:
    main: { type: postgres }
    search:
      type: elasticsearch
      index-prefix: shop
  log:
    store: main
  aggregates:
    "[shop.order]":
      query:
        snapshot:
          store: search
        events:
          store: search
```

| 配置项 | 设置 | 默认值 |
| --- | --- | --- |
| `wow.stores.<name>.client` | 存储写入时使用的 `Rest5Client` bean | 唯一的那个 `Rest5Client` |
| `wow.stores.<name>.query-client` | 第二个 `Rest5Client`，即查询专用的连接池 | 存储的 `client` |
| `wow.stores.<name>.index-prefix` | 每个索引名的前缀：`shop_wow_snapshot__…`、`shop_wow_events__…` | 无 |
| `wow.stores.<name>.refresh` | 快照写入何时变得可检索：`none`（在索引的刷新间隔内）、`wait-for`（写入返回时——避免全局开启或用于高写入索引，见[读到自己的写入](#reading-your-own-write)）或 `immediate` | `none` |
| `wow.stores.<name>.ddl` | 是否创建索引，并为状态和事件的 body 字段以及访问属性建立映射 | `wow.ddl` |
| `wow.stores.<name>.reindex-requests-per-second` | 为后来映射的字段重新索引已有文档的速度（[见下文](#field-mapped-later)）；`0` 表示不限 | `1000` |
| `wow.stores.<name>.operation-timeout` | 它的每个请求的调用方最多等待应答多久（[见下文](#a-server-that-stops-answering)） | `wow.elasticsearch.operation-timeout`，`30s` |
| `wow.aggregates.[<context>.<aggregate>].snapshot.store` | 聚合快照所在的存储，命令从它加载状态，状态读取也读它；也可以是 Elasticsearch（[下文](#only-snapshot-store)） | `wow.snapshot.store`，否则为日志的存储 |
| `wow.aggregates.[<context>.<aggregate>].query.snapshot.store` | 它的快照查询所读取的存储；不是它自己的存储时，这个存储就为这些查询保存一份它的快照副本 | 它自己的快照存储 |
| `wow.aggregates.[<context>.<aggregate>].query.events.store` | 它的 `events` 查询所读取的存储 | 日志的存储 |

每个索引都在它的 `_meta` 中记录自己的布局，并拒绝期望另一种布局的存储。

### 索引及其别名 {#indices-and-aliases}

存储的索引有：每个聚合的快照 `[<prefix>_]wow_snapshot__<context>__<aggregate>`、事件搜索 Sink 的事件 `[<prefix>_]wow_events__<context>__<aggregate>`（[事件检索](#event-search)），以及另一个 `[<prefix>_]wow_snapshot_table`：每个快照索引一个文档，记录这张表认领的状态修订版本、访问模式、认领纪元与重建状态，就像 PostgreSQL 和 MongoDB 的 `wow_snapshot_table` 为它们的表记录的那样。每个索引都是一对：别名 `<name>` 之后的具体索引 `<name>--1`，是别名的写入索引。存储按这个名字读写。每次写入都要求 Elasticsearch 在这个名字不是别名时拒绝它（`require_alias`），所以无论索引为何缺失，写入都不会建出一个由 Elasticsearch 猜测映射的索引：
- `ddl: auto` 用一个请求同时建出这一对：索引和它的别名。
- `ddl: validate` 在别名缺失时拒绝存储，指名这一对，并检查别名之后那个索引的布局。
- **事件索引在节点启动时检查**：凡由某个聚合的 `query.events.store` 指到这里的，都在节点接受命令和查询之前检查。在 `validate` 下缺失的，或如以下各条所说有所不同的，会让启动失败，且一次失败就指名所有这样的索引。在大于 0 的 Sink 检查点之下缺失，说明它是被删除的，不会让启动失败：Sink 暂停，见下文。集群无法访问，或账号无权读取索引（`403`），同样不会（接受连接却不应答的集群会先拖慢启动至多一个 `operation-timeout`）：节点照常启动，以一条警告指名这个 Sink，在后台重试，期间把 `sinks` 报告为 `DEGRADED`。
- 在 `auto` 和 `validate` 下，已存在的别名之后的索引必须持有 Wow 定义所声明的每一项设置（例如 `index.mapping.ignore_malformed`），并按定义映射它声明的每个参数：`dynamic`、`date_detection`、`numeric_detection`、动态模板，以及每个属性的类型和参数，逐层深入每个 object 和 nested 属性。否则存储被拒绝，并按设置键或路径逐一指出不同之处（`index.mapping.ignore_malformed is "false", where this version declares "true"`、`properties.tenant_id.type is "text", where this version maps "keyword"`）。定义之外的设置（例如 `refresh_interval`、`number_of_shards` 或 `number_of_replicas`）以及索引在定义之外映射的东西（例如动态对象新增的属性）不构成理由。索引里没有日志之外的数据：删除 `<name>--1` 并从日志重建（[重建](#rebuild)），`ddl: auto` 会按声明创建它。把 `schedules` 映射为 object 的 10.0 候选版所建的快照索引，需要这样重建一次；在 `ddl: none` 下没有任何检查比对映射，重建之前，按调度查询它会被拒绝。
- `ddl: none` 什么都不创建，只检查一件事：已存在的索引必须在映射的 `_meta`（`wow_index`、`wow_format`）里记录着本版本读取的布局，记录着别的布局的，在第一次使用时被拒绝，事件索引则在启动时。还不存在的索引每次使用都会再查一次，所以更新的版本在节点运行期间以另一种布局建出的索引也会被拒绝。写入一个缺失的别名会失败，并指名它。
- 指向多个索引的别名，或不是其索引写入别名的别名，会被拒绝并指名；Wow 不经由这样的别名写入。
- **节点运行中被删除的索引**会让下一次写入失败，而不是以猜测的映射被重新建出。在 `wow_snapshot_table` 中有记录的快照索引不会被重新建出：它的表在记录之下被删除了，在提高它的代数之前不再对外服务（[在记录之下被删除的快照表](./replay#fill-it-again-raise-its-generation)）；在每一种 `ddl` 下它的查询都被拒绝，包括 `none`。在当前一代大于 0 的 Sink 检查点之下缺失的事件索引同样不会被重新建出：写入与启动准备以公共故障（`SinkDestinationRemovedException`）失败，暂停该分区而不停放聚合，`events` 查询应答 `409` `wow.query.dataset-unavailable`（在 `ddl: none` 下或未运行 Sink 的节点上同样如此），直到提高 `wow.stores.<name>.sink.generation` 并重启节点（[重建](#rebuild)）。原地清空或手工重建的索引无法与完整索引区分：请改为提高代数。
- **与别名同名的具体索引**（而非写入别名）会被存储拒绝并指名：删除它，再从日志重新填充（[重建](#rebuild)）。
- **没有别名的 `<name>--1` 索引**在 `auto` 和 `validate` 下会被拒绝并指名：它被删除之后，不要求别名的写入（例如 10.0 候选版运行的重写）让 Elasticsearch 又把它建了出来，或者它的别名被移除了。`ddl: auto` 无法在它旁边建出这一对。查看它，删除它，再从日志重新填充（[重建](#rebuild)）：`ddl: auto` 在下次启动时建出这一对。

`--1` 为以后的版本在同一个别名之后重新索引留出余地；10.0 中没有任何东西会移动它。这样的重新索引需要在别名移到新索引之前，把每个文档都放进新索引，并让别名只指向它：事件检索 Sink 的盖章按 ID 读取每个文档，经由指向多个索引的别名时，Elasticsearch 会拒绝这种读取；索引不持有的版本会被略过（[事件检索](#event-search)）。`ddl: auto` 和 `validate` 拒绝指向多个索引的别名；在 `ddl: none` 下没有任何检查，经由这种别名的盖章会失败。若节点的账号不能建索引，就用能建索引的账号以 `ddl: auto` 建出这一对一次。或者手工建出：`<name>--1`，带上 `ddl: auto` 会给它的映射，以及 `"aliases": {"<name>": {"is_write_index": true}}`。

### 服务器不再应答 {#a-server-that-stops-answering}

存储的每个请求，无论写入、加载还是查询，其调用方最多等待 `operation-timeout` 得到应答，与 MongoDB 或 PostgreSQL 存储的调用一样（后台快照形态新鲜度检查至少等待 2 分钟，服务端搜索超时为 115 秒，除非客户端自身的响应超时先结束它）：超过它，调用方以暂时性错误失败。超时为零或负数会拒绝启动并指出该键。加载失败的命令重放它的日志，写入失败的快照订阅暂停它的分区并重试。

这个上限约束的是调用方，而不是连接。存储不取消任何请求：HttpClient 5 会保留交换被取消的复用连接，并且会在一条新连接上重新执行在字节写出前被取消的请求，而那条连接没有任何东西会释放。请求在应用的 `Rest5Client` 中继续运行，它的连接在服务器应答或重置连接时释放，或者在客户端自己的响应超时时释放。服务器被暂停期间，客户端的连接池可能被占满：之后的请求等待连接，它们的调用方仍在上限处失败；服务器恢复应答后，这些连接随之归还。

连接被占用多久，由客户端决定：

- **Spring Boot 的客户端**（`spring.elasticsearch.*`）没有响应超时。`spring.elasticsearch.socket-timeout`（默认 30 秒）不会结束连接池复用的连接上的交换，所以被暂停的服务器会一直占着它的连接，直到它应答。用一个 `Rest5ClientBuilderCustomizer` bean 设置响应超时：

<!-- sample: fragment -->

```kotlin
import co.elastic.clients.transport.rest5_client.low_level.Rest5ClientBuilder
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.core5.util.Timeout
import org.springframework.boot.elasticsearch.autoconfigure.Rest5ClientBuilderCustomizer
import org.springframework.context.annotation.Bean

@Bean
fun elasticsearchResponseTimeout(): Rest5ClientBuilderCustomizer = object : Rest5ClientBuilderCustomizer {
    override fun customize(builder: Rest5ClientBuilder) = Unit

    override fun customize(builder: RequestConfig.Builder) {
        builder.setResponseTimeout(Timeout.ofSeconds(30))
    }
}
```

- **手工构建的客户端**在它的 `Rest5Client.builder` 上用 `setRequestConfigCallback { it.setResponseTimeout(Timeout.ofSeconds(30)) }` 设置。

在客户端的响应超时内没有应答的请求会失败，它的连接被关闭，并且不会被重新执行。响应超时约束客户端的每个请求，所以要设得比存储最长的请求更长，例如一次检索或一次批量写入。

## 快照查询 {#snapshot-queries}

`query.snapshot.store` 指向 Elasticsearch 存储的聚合，它的快照查询就从那里提供，使用与任何后端相同的[查询语言](../reference/query-language)和能力描述符。存储的查询在它的查询舱壁下运行：`wow.stores.<name>.query.max-concurrent`，默认为写连接池每个路由连接数的四分之一，至少为 2；有 `query-client` 时则是它的整个连接池。超出的查询会短暂等待，然后以 429 `wow.query.busy` 回答。

**投影省下什么。** 快照里的数字按写入时的样子读回，小数位数也不变。Elasticsearch 只给出文档的一部分时，会把其中的小数变成双精度，所以投影只要保留状态的任何字段，查询就从它那里读取完整的快照，再由节点裁剪：一页 100 份、每份 8 KB 的快照，在这条连接上约为 860 KB，无论显示的字段多么少。只含状态以外字段的投影（例如 `aggregateId` 和 `version`）把状态留在 Elasticsearch 里，同样一页约 10 KB。`events` 查询对提交的事件也是如此，其中的数字按提交时的样子读回，访问属性重新盖章之后也一样。

**内存放不下的应答。** 客户端把每个应答都放在内存里，不接受超过 100 MiB 的应答，约合 10,000 份 10 KB 的快照；Elasticsearch 也会拒绝它自己的内存放不下的检索（它的熔断器）。列表每个请求至多要 10,000 条记录。放不下时，它改要其中的十分之一再问一次，最少到一条，之后一直用这个大小，所以快照再大，列表也能完整返回。`cursor` 的一页也是如此。可续读的流每一块都从头这样做，所以快照超过约 200 KB 时，把 `wow.query.stream.chunk-size` 设小一些。

- **`paged` 查询是一个请求**，它的行和总数属于同一时刻。每份快照约 1 MB 起，100 条的一页就超出上限；约 100 KB 起，1,000 条的一页也是，无论它显示的状态字段多么少。它以 `wow.query.failed` 失败，消息写明上限；拒绝的是 Elasticsearch 时则为 `wow.storage.unavailable`；重试的结果相同。改用更小的 `size`，或用 `cursor` 读取。
- **堆不比第一个请求大多少的 Elasticsearch 节点**，可能连之后更小的请求也拒绝。列表这时以 `wow.storage.unavailable` 失败，而且在堆腾出来之前，这个节点也拒绝别的请求，包括快照的写入和加载：给节点更大的堆，或用 `size` 较小的 `cursor` 读取。

**慢速流上的时间点续期。** 多页列表流和复合聚合在消费者读取期间会在后台持续续期 Elasticsearch 时间点（point in time），因此单条记录处理较慢时不会在一分钟后触发 `search_context_missing_exception`。流保持打开期间，Elasticsearch 会保留该时间点引用的段，且流会一直占着存储查询舱壁的一个许可（未设置 `max-concurrent` 且与写入共享默认每路由 10 连接池时起步为 2、自适应最高 5；独立 `query-client` 则从其整个连接池起步）；将 `wow.query.unbounded-timeout` 设为 `0` 且一直停住的消费者会持续占着这些资源直到流结束或被取消，并可能导致该存储上的其他查询返回 429 `wow.query.busy`。Elasticsearch 节点重启仍会丢失已打开的时间点，此时流会失败，需要调用方重新运行。

忽略大小写的 `contains`、`starts-with` 或 `ends-with` 以 `regexp` 发送，`value` 的每个字母成为与它折叠在一起的所有字符组成的字符类（`äR` 即 `[Ää][Rr]`），因为 Elasticsearch 自己的 `case_insensitive` 只折叠 ASCII 字母。它与每个后端的比较方式相同，都按 Unicode 的简单大小写折叠（[查询语言](../reference/query-language#strings)）。它的模式最多 1,000 个字符，即 Elasticsearch 默认的 `index.max_regex_length`，约合 `value` 的 250 个字母：更长的 `value` 在发出任何请求之前就被回答 `storage-unsupported`。调高索引设置不会调高这个上限。

**`contains` 与 `ends-with` 的前导通配符代价。** 区分大小写的 `contains` 和 `ends-with` 过滤会翻译为 `keyword` 字段上的前导通配符 `wildcard` 查询（`*value*` 或 `*value`），忽略大小写的 `contains` 和 `ends-with` 则翻译为带前导通配符的 `regexp` 查询。与 `eq` 或区分大小写的 `starts-with`（编译为 `prefix` 查询）不同，前导通配符必须在每个分片上扫描该字段的整个词项字典，查询代价随字段不同取值的数量增长，在高基数字段和大索引上可能变慢或消耗大量 CPU。大规模场景下，精确匹配优先使用 `eq`，前缀匹配优先使用区分大小写的 `starts-with`，自然语言文本检索则优先在 `@QueryText` 字段上使用按词 `search`（[全文检索](#full-text-search)）。

在聚合的 `elements` 作用域内（Elasticsearch 在只保存各元素字段、不保存根记录键的嵌套文档上求值），`ANY`、`FIRST` 和 `LAST` 无法按根记录的键（`tenantId`、`aggregateId` 或 `version`）打破并列：`ANY` 返回匹配元素中出现次数最多的值，而非按记录键排序的第一个值；`FIRST` 和 `LAST` 在 `orderBy` 并列时按分片的内部顺序决定结果（不同分片数下可能不同）。在根记录层级上，三者均遵循标准的并列打破规则。

**运行脚本的聚合。** `stddev` 和 `variance` 以 `scripted_metric` 聚合运行，对表达式或派生指标的聚合也会运行脚本，它们都是内联的 Painless 脚本。Elasticsearch 默认允许这些脚本。限制脚本的集群必须在 `script.allowed_types` 中保留 `inline`；设置了 `script.allowed_contexts` 时，要列出 `aggs_init`、`aggs_map`、`aggs_combine` 和 `aggs_reduce` 这几个上下文；并让 `search.aggs.only_allowed_metric_scripts` 保持 `false`。否则它会拒绝用到 `stddev` 或 `variance` 的查询。

状态和事件 body 中的字符串字段映射为带 `ignore_above: 8191` 的 `keyword`，以免超过 Lucene 32,766 字节词项上限的值导致写入失败。超过 8,191 个字符的字符串仍保存在 `_source` 中，快照加载和列表行均可原样读回，根层级的 `exists` 与 `isNull` 过滤也仍通过 `_ignored` 识别它；但它不会被索引，也没有 doc value：等值、范围、字面匹配、排序、`TERMS` 分组、表达式以及基于 doc value 的 `ANY`、`FIRST` 和 `LAST` 聚合都会跳过它。描述符会在 `overlong-keyword-skipped` 约束中列出所有受影响的字段。

状态和事件 body 中的日期字符串映射为 `date`，它保留到毫秒。过滤不受影响，因为查询在每种存储上都按毫秒比较日期。排序会受影响：同一毫秒内的两个时刻视为相等，只有排序的下一个字段能区分先后。Wow 不使用能保留其余小数位的 `date_nanos`，因为它只能表示大约 1970 年到 2262 年的日期。其他日期（例如 1965 年的生日，或用 9999 年表示的无限期）会留在 `_source` 中而没有索引（`index.mapping.ignore_malformed`），过滤和排序会漏掉它们，且不报错。

状态或事件 body 中可能超出 `Long` 的整数，即 `BigInteger`、`ULong` 和 schema 没写 `format` 的整数，只能做存在性过滤：不能按值匹配，没有范围、排序和聚合。Elasticsearch 没有哪种字段装得下所有这样的整数。索引把它映射为 `long`，超出的值像上面的日期那样留在 `_source` 中而没有索引，按这个字段查询会漏掉它的记录，且不报错。描述符不列出这个字段的其他算子，用到它们的查询会被拒绝（`unsupported-capability`）。请在聚合自己的存储上查询它，或者把它存成 `Long` 或 `String`。

### 读到自己的写入 {#reading-your-own-write}

命令的 `snapshot` 等待从不覆盖副本：聚合自己的快照存储包含该提交时它就结束。它的 `queryable` 等待则在副本的订阅 `wow.snapshot:<store>` 写入该提交后结束（[等待](../concepts/waits)）。在默认的 `refresh: none` 下，检索在这次写入之后、索引的刷新间隔内才能看到该提交，所以提交命令后重新加载列表的页面仍可能看不到它。

提交后重新加载列表的页面，在 `refresh: wait-for` 的存储上等待 `queryable`。这样副本的每次写入都在检索能看到它之后才返回，页面重新加载的列表就包含这次提交。代价落在页面等待的每个命令上：等待最多晚结束一个刷新间隔。它还把副本的订阅限制为每个刷新间隔至多四个进行中的写入，每个至多 `wow.snapshot.write-batch` 个快照（默认 256），在 Elasticsearch 默认一秒的刷新间隔下约为每秒一千个聚合。超过这个量，副本就会落后。避免全局开启或在高写入索引上启用 `refresh: wait-for`：在持续写入负载下，每批写入都等待刷新会显著放大集群的索引刷新与 Lucene 段合并开销。内部元数据（`wow_snapshot_table`）与过期标记（`markStale`）写入从不触发刷新，后台重建重写在 `refresh: wait-for` 下也不会等待刷新。跨聚合快照批次使用 Elasticsearch 的多索引 `_bulk` 端点，要求保持默认的 `rest.action.multi.allow_explicit_index: true` 设置。

另一种做法是让这个类型的查询留在它自己的存储上，不要副本。这样它的列表读取命令所写的数据库，`queryable` 与 `snapshot` 是同一个等待，也没有任何东西等待刷新。只为搜索引擎比数据库更擅长的查询选择副本：全文检索、对大量数据的聚合。

map（键不固定的对象，如 `Map<String, String>` 或 `Map<String, Item>` 属性）映射为一个带 `ignore_above: 8191` 的 `flattened` 字段，无论它在状态上、在状态某个列表的元素里，还是在事件的 body 里。在列表元素或事件 body 里时，对键的过滤写在其数组的 `element-match` 之内。键下的值能做什么，由这个字段决定：

- **字符串按整个值匹配**：`eq`、`ne`、`in`、`not-in` 和 `is-empty-string`；键下是字符串列表时还有 `contains-all`。超过 8,191 个字符的字符串会保存但不会被索引，所以 `eq` 和 `in` 会漏掉它，`ne` 和 `not-in` 会保留它。
- **`exists`、`is-null` 及其反面会被拒绝**，因为 Elasticsearch 不会指出 `flattened` 字段因过长而略去了哪个值。`is-not-empty-string` 也要判断存在性，同样被拒绝。只有你自己映射、且 `flattened` 字段没有设置 `ignore_above` 的索引才接受它们。
- **数字、布尔值和日期不能按值匹配。** 这个字段把每个值作为文本索引，而查询按数值大小比较数字，按时刻比较日期。
- **键下的任何值都不支持** `starts-with`、`contains`、`ends-with`、范围、相对时间、排序和聚合。
- **直接作为列表元素的 map（`List<Map<...>>`）以及键下对象列表中的字符串（`Map<String, List<Item>>`）**会在 `dynamic` 中以空算子列出以供读取：它们的数组落在 `flattened` 字段内而非 `nested`，因此在 Elasticsearch 上不支持 `element-match` 或过滤算子。

用到上述任何一种的查询都会被拒绝（`unsupported-capability`）。描述符的 `dynamic` 列出查询能读取的每个 map 的模式，算子与上文完全一致。`Map<String, Long>` 的算子为空，而它的 `types` 仍告诉客户端要精确读取其中的数字。

快照的文档和事件检索的文档还保存 `access_present`：聚合持有的每个访问属性下为 `true`，单值属性有值时，多值属性无论空或不空。Elasticsearch 不为空数组建立任何索引，所以访问策略从这里读出某个属性是否存在，在 Elasticsearch 上授予的聚合与在任何存储上、与状态读取时相同。属性声明之前写下的文档没有它，就像属性在其中缺失一样，直到聚合的下一次提交或访问遍历再次写它。

它们还保存 `access_null`：一个按名称排序的 `keyword` 数组，列出文档的盖章持有的每个值为显式 null 的声明属性；内置的 owner 和 space 以及有值的声明属性都不记入其中。Elasticsearch 同样不为 null 建立索引，所以只有它能区分声明了却没有值的属性（策略的 `isNull()` 编译为 `access_null` 上的单个 term 查询并授予）和此后才声明的属性（正反都不授予）（[归属与访问](../guide/ownership)）。过滤条件对声明属性的 `exists` 和 `not exists` 检查 `access_present.<name>` 或 `access_null` 任一成立，与 MongoDB、PostgreSQL 读键一样：值为 null 的也算存在；对内置属性则读其值，因为那些存储不写值为 null 的内置属性。每个索引创建时的映射都包含这个字段。

## 全文检索 {#full-text-search}

状态或事件 body 中的字符串字段映射为 `keyword`：按整个值匹配，等值、`contains`、`startsWith`、排序和分组都是这样匹配的。只有 schema 把它标为供人按词检索的文字时，它才可以按词检索：属性上的 `@QueryText`（[描述类型说明不了的东西](../guide/queries#describe-what-types-cannot)）、Manifest 中的 `x-wow-text`、代码中声明的 `text()`。标记过的字段会得到一个 `text` 子字段，由索引默认的分析器分析，能力描述符把它列入 `search` 可以指定的字段：`record.search.fields`，或它所在元素的。

- **指定了字段的 `search`** 读这些字段，每个都必须标记过；否则回答 `unsupported-capability`。
- **没有指定字段的 `search`** 读记录中（元素之外）标记过的字段，即 `record.search.fields` 列出的那些。一个都没有标记时，回答 `model-search-unsupported`。
- **短语检索** 要求它读的每个字段都支持短语，每个 `text` 子字段都支持。

只标记供人按词检索的文字，例如名称、描述、备注或原因。ID、枚举、编码和引用按整个值匹配，为它们的每个词建索引只会占用空间和索引时间。

后来才给字段加上标记时，会给索引加上 `text` 子字段，并重新索引此前写入的文档（[见下文](#field-mapped-later)）。去掉标记后，子字段留在映射中，但该字段不再能按词检索。一个索引名对应多个索引（例如滚动索引上的别名），而只有其中一部分映射了子字段时，该字段仍可按整个值匹配，等每个索引都映射了它才能按词检索。

## 后来映射的字段 {#field-mapped-later}

状态和事件 body 的字段在查询第一次加载聚合的 schema 时建立映射（`ddl: auto` 下），所以 schema 后来新增的字段，是在已经有文档的索引上建立映射的。这些文档会在后台由一个节点逐页重新索引，每个文档保持原样，好让新字段也能找到它们。重写读取的是索引上一次刷新时的内容，所以节点会先刷新索引：映射之前刚写入的文档也会被重新索引。重写结束之前，按新字段过滤、排序或分组的查询会漏掉映射之前写入的文档：结果是不完整的，该索引的每次查询——无论是快照还是事件、不论查询提到哪些字段——都会带上 `Wow-Freshness: rebuilding`（在 `ddl: validate` 或 `none` 下，节点会在查询之外至多每 10 秒重读一次映射，在 `_meta.wow_rewrite` 清除后结束这一状态）。

由于重写保持每个文档的 `_source` 不变，它**不会**重放事件日志，也**不会**更新快照文档中的 `schema_fingerprint`。即使重写无错完成（没有文档被拒绝且 `_meta.wow_rewrite` 已清除），状态结构变更前写入、尚未重写的历史快照仍保留旧的 `schema_fingerprint`，快照查询会继续报告 `Wow-Freshness: behind`（启动时及每小时检查一次），直至所有旧形态快照都被重写——提高 `@AggregateRoot(stateRevision)` 可提前一次性重建（[调整状态结构](../guide/event-evolution#change-the-state-s-structure)）。

访问属性也以同样的方式、按声明的类型建立映射：字符串为 `keyword`，整数为 `long`，布尔为 `boolean`，多值属性按其值映射；事件检索索引还把内置的 owner 和 space 作为字符串映射。快照索引的访问属性在节点启动时也会建立映射。否则 Elasticsearch 要等到某个文档持有某属性的值才映射它，在那之前比较它的策略（还没有任何东西共享给任何人时的 `sharedWith contains`）会被拒绝，而不是得到应答。访问属性的映射不会重新索引任何文档：索引没有映射的属性，不会有文档持有它的值。`ddl: validate` 下，快照索引缺少某个声明属性的映射，或以不同于声明的类型映射声明属性或状态字段时，节点拒绝启动并点名它。`ddl: auto` 下，快照索引已以其他类型映射声明属性或状态字段时，节点仍可启动，也照样为索引所缺的字段建立映射，但在索引重建前，每个节点的就绪状态都保持 `DOWN`：Elasticsearch 不能原地改变字段的类型，所以要重建索引，即删除它并提高其代数，从日志重新填充（[重建与重放](./replay)）。在 `auto` 和 `validate` 下，每个节点都以 ERROR 把这样的字段记录一次，事件检索索引的也一样，写明每个字段、它映射成的类型、声明的类型和这个处理办法。事件检索索引的访问属性只在 `ddl: auto` 下建立映射，也没有启动检查覆盖这些映射：在 `validate` 或 `none` 下要自己补上这些映射，否则比较一个还没有任何事件流持有其值的属性的策略会被拒绝。在没有东西为它们建立映射的地方，即 `validate` 或 `none` 下的事件检索索引和 `none` 下的快照索引，节点对每个索引告警一次，点名索引所缺的声明属性。10.0 预发布版创建的索引随升级重建（[升级](./upgrades#stores-and-formats)）；保留下来的索引与任何索引一样，在下次启动时补上所缺的映射。

重写以每秒 `reindex-requests-per-second` 个文档的速度运行，默认 1,000，每页至多 200 个。按默认值，一百万个文档约需 17 分钟，一千万个约需 3 小时。集群负载高时调低它；需要尽快用上新字段时调高，或设为 `0` 不限速。

每一页都经由别名写入，与存储的每次写入一样（`require_alias`），并且不碰读取之后又变化的文档：那次写入已经索引了新字段。所以重写期间被删除的索引保持删除：下一页会失败，这次重写随之作废，因为已经没有东西需要重新索引。

运行重写的节点在开始时记录 `Elasticsearch index [<index>] indexes its earlier documents again for [<fields>], in pages`，正常结束时记录 `Elasticsearch index [<index>] indexed its earlier documents again for [<fields>] in pages`：此后按新字段的查询就是完整的。加载该 schema 的其他节点都跟踪这次运行：该索引的查询让它被查看，每个节点最多每 10 秒一次，查看与查询分开进行，查询既不等待查看，也不会因它失败。

**无论多少个节点加载该 schema，都只由一个节点重写索引**：十个节点滚动发布，文档只以 `reindex-requests-per-second` 的速度重新索引一遍，不是十遍。节点之间通过索引达成一致：索引的映射在 `_meta.wow_rewrite` 中记录哪些字段待重写、正在进行的是哪一次运行，它与 `wow_index` 和 `wow_format` 并列（布局检查会忽略它；`ddl: validate` 和 `none` 读取它以报告 `Wow-Freshness: rebuilding`，但不接手重写）：

```json
{
    "fields": ["state.name", "state.code"],
    "covers": ["state.name"],
    "claim": "<owner>:<n>"
}
```

- `fields` 是待重写的字段。一个都不剩时，整个条目被移除。
- `covers` 是正在进行的这次运行所了结的字段。期间另一次发布映射的字段只加入 `fields`，等这次运行结束后再单独运行一次。
- `claim` 是正在进行的这次运行。节点写入自己的认领，等待两秒，认领仍在才开始；进行期间每分钟更新一次认领。三分钟没有变化的认领，属于已经停止的节点：由另一个节点接手，从第一页重新开始。

Elasticsearch 整个替换映射的 `_meta`，不做任何比较，所以耽搁超过这两秒的映射请求仍可能引出第二次运行。它只是把同样的文档原样再索引一遍，除了耗时没有别的代价；认领已不在的那次运行在下次更新认领时停止。

Elasticsearch 暂时处理不了某一页（`429`、`502`、`503`、`504`、连接被重置或超时）时，这次运行并不结束：时间点仍打开着，这一页就地重试，最多尝试十次，间隔从 100 毫秒增长到 10 秒，合计约半分钟；如果只有部分文档被拒绝，就只重写这些文档。结束运行的那次刷新也这样重试。只有重试后仍然失败的运行，或所在节点已经停止的运行，才从第一页重新开始。运行失败时，以 WARN 记录索引、字段和何时重新运行：在退避时间（起初 10 秒，同一次重写每失败一次翻倍，最长 10 分钟）过后的下一次该索引的查询时。映射尚未被所有节点确认，或者集群已应用映射而调用本身失败时，重写也在之后的某次查看时运行，前提是读到索引记录着待重写。如果节点在重写尚未完成时停止，在 `ddl: auto` 下加载该 schema 的节点（重启后的节点或其他节点）会在认领三分钟没有变化之后接手。运行结束后若未能清除这个条目，则在后续查看时重试清除，不会再运行一次。

值不符合新映射的文档会被跳过，其余文档都重新索引：每次运行都会遇到那个文档。节点以 ERROR 记录一次有多少文档被拒绝，并点名前十个。只要有文档被拒绝，这次重写就会继续留在 `_meta.wow_rewrite` 中，`ddl: auto` 节点上该索引的查询会带上 `Wow-Freshness: behind`（`ddl: validate` 和 `none` 节点会继续报告 `Wow-Freshness: rebuilding`，直到 `_meta.wow_rewrite` 被清除）——按新字段检索时缺失的只是这些被拒绝的文档，其余更早的文档都已重新索引。该节点不会再运行这次重写；之后加载该 schema 的节点会重新运行它，并在每个被拒绝的文档都重新写入，或索引被重建（[重建](#rebuild)）后清除欠账。

建立映射和重写用的是该存储的查询所用的账号；配置了 `query-client` 时，就是它的账号。在 `ddl: auto` 下，这个账号除 `read` 外，还需要该索引上的 `write` 和 `manage` 权限，用来重新索引文档、刷新索引和写入映射。

10.0 候选版把待重写的字段记录为一个单纯的数组，或以 `task` 代替 `claim` 记录运行。数组不会被沿用：留有这种数组的索引不再有待重写的字段。如果升级时它的重写还没有结束，请重建索引（[重建](#rebuild)）。`task` 则与认领一样被跟踪：条目三分钟没有变化之后，由一个节点接手重写。

索引的映射写明它是否还有待完成的重写；每个已有文档都重新索引后，回答为 `{}`：

```bash
curl "$ELASTICSEARCH_URL/shop_wow_events__shop__order/_mapping?filter_path=*.mappings._meta.wow_rewrite"
```

要调整正在进行的重写的速度，请以另一个 `reindex-requests-per-second` 重启节点：重写会从第一页重新开始。

## 索引的字段上限 {#field-limit}

一个索引最多映射 `index.mapping.total_fields.limit` 个字段，默认 1,000 个；超过它的映射请求，Elasticsearch 会整个拒绝。`ddl: auto` 下，存储在建立映射之前先按索引当前的上限计数，算法与 Elasticsearch 相同：

- 状态的每个字段，或事件 body 的每个字段；几个事件以相同方式声明的字段只算一次；
- 每个对象、每个对象列表，除它所含的字段外，自身也算一个字段；
- 标记了 [`@QueryText`](#full-text-search) 的字符串的 `text` 子字段；
- 每个访问属性，以及它的标记 `access_present.<name>`：文档一旦持有该属性的值就会加上这个标记，所以要为它留出位置；
- map 只算一个字段，不论有多少键；
- Wow 自己的字段，快照索引 33 个，事件索引 22 个。快照的 `schedules` 占其中 9 个，不论有多少个键。

索引放不下全部字段时，一个也不加：不建立任何映射，也不留下待完成的重写。对快照索引，节点不会启动；对事件检索索引，该聚合的每个 `events` 查询都会失败，直到调高上限，Sink 则照常写入。存储以 ERROR 记录这次拒绝，写明索引已有的字段数、将要增加的字段数、上限，以及调高上限的请求。在索引上调高上限即可，不需要重建，这项设置也不在 Wow 的布局检查范围内；然后重新启动节点。运行中的节点会在下一次 `events` 查询时自行建立映射：

```bash
curl -X PUT "$ELASTICSEARCH_URL/shop_wow_events__shop__order/_settings" \
  -H 'Content-Type: application/json' \
  -d '{"index.mapping.total_fields.limit": 2000}'
```

之后创建的索引，例如重建出来的，又会从默认值开始。在索引模板中设置上限，并使 `index_patterns` 匹配具体索引名（`<name>--1`，例如 `"<name>*"` 或 `"shop_wow_events__*"`），而不仅是别名，这样 `ddl: auto` 创建它时就会带上：

```bash
curl -X PUT "$ELASTICSEARCH_URL/_index_template/shop-wow-events" \
  -H 'Content-Type: application/json' \
  -d '{"index_patterns": ["shop_wow_events__*"], "priority": 500, "template": {"settings": {"index.mapping.total_fields.limit": 2000}}}'
```

Elasticsearch 只应用匹配的模板中优先级最高的那一个，所以把这个上限和这些索引的其他设置（如 `number_of_shards`）放在同一个模板里。

### 快照索引模板 {#snapshot-index-template}

在 `ddl: auto` 下，Wow 创建具体快照索引（`[<prefix>_]wow_snapshot__<context>__<aggregate>--1`）时不声明 `number_of_shards`、`number_of_replicas` 或 `refresh_interval`，因此 Elasticsearch 会采用集群默认值（通常每个聚合索引 `1` 主分片 + `1` 副本 = `2` 个分片，`refresh_interval: 1s`）。在包含大量聚合类型的多服务集群上，请在节点建索引**之前**配置匹配 `[<prefix>_]wow_snapshot__*` 的索引模板，将分片总量控制在 `cluster.max_shards_per_node`（每个数据节点默认 `1,000`）与集群状态/堆开销预算内，并预设合理的字段数上限：

```bash
curl -X PUT "$ELASTICSEARCH_URL/_index_template/shop-wow-snapshots" \
  -H 'Content-Type: application/json' \
  -d '{
    "index_patterns": ["shop_wow_snapshot__*"],
    "priority": 500,
    "template": {
      "settings": {
        "number_of_shards": 1,
        "number_of_replicas": 1,
        "index.mapping.total_fields.limit": 2000
      }
    }
  }'
```

- **模板只放布局检查之外的设置：** `number_of_shards`、`number_of_replicas`、`refresh_interval`、`index.mapping.total_fields.limit` 与 `index.mapping.nested_objects.limit` 均不在 Wow 的布局检查范围内，`ddl: auto` 创建 `<name>--1` 时会干净合并这些设置。
- **副本数与 `refresh_interval` 权衡：** 凡是将 Elasticsearch 作为**唯一快照存储**的聚合（[见下文](#only-snapshot-store)），请保持 `number_of_replicas: 1`（或更高）——设为 `0` 时失去任一数据节点就会导致这些索引不可用（状态读取返回 `503`，节点退出就绪）。将 `number_of_replicas` 设为 `0` 以减半分片数仅适用于可接受重建前短暂不可用的**查询副本**。调高 `refresh_interval`（例如 `"5s"`）可降低高写入查询副本的段合并开销，但会等比例拉长 `refresh: none` 下的检索可见延迟、拉长 `refresh: wait-for` 下的命令等待延迟，并把每刷新间隔 4 批的写入上限等比例压低（`5s` 下从约每秒 1,000 降至约 200 个聚合）。
- **不要覆盖 Wow 声明的设置或映射：** 切勿在模板中将 `index.mapping.ignore_malformed` 设为 `false`，也不要写入与 Wow 冲突的 `mappings`（`dynamic`、`date_detection`、`numeric_detection`、`dynamic_templates` 或系统字段类型）——`ddl: auto` 与 `ddl: validate` 会拒绝布局不符的索引（[索引及其别名](#indices-and-aliases)）。
- **模板只作用于新建索引：** 修改模板不会影响已有具体索引。如需调整已有快照索引的 `number_of_shards`，请删除 `<name>--1` 并提高其快照代数（[重建](#rebuild)）；`number_of_replicas`、`refresh_interval` 与 `index.mapping.total_fields.limit` 则可直接通过 `PUT /<alias>/_settings` 在线调整。

## 事件检索 {#event-search}

事件检索 Sink 把每次提交写成 `[<prefix>_]wow_events__<context>__<aggregate>` 中的一个文档：`events` 模型的记录、它的系统字段，以及作为嵌套数组 `events` 的事件，每个事件带着名字、修订号和 body，以较旧修订存储的事件先升级到当前修订。文档的 ID 是提交的标识，即租户、聚合 ID 和版本，所以再次写入同一次提交不会增加文档，也不改变其中的事件：只有它的访问属性可能换成更晚版本的。body 字段根据 Manifest 的事件 schema 建立映射；两个事件以不同类型声明的字段不建立映射。索引已映射为值、而事件的后一个修订改成对象（或反过来）的字段保持原来的映射：查询不能按它的新形态过滤、排序或分组，其他字段的查询照旧。索引拒绝新形状的提交，这些提交会停放。重试解决不了，只有清空索引并让 Sink 进入新一代才行（[重建](#rebuild)）。body 中的 [`@Sensitive`](../guide/queries#where-masking-stops) 值按原样写入索引：`events` 查询在返回时脱敏，直接读索引的人读到的是原始值，所以索引的权限就是边界。

`query.events.store` 指向 Elasticsearch 存储的聚合，它的 `events` 查询从那个索引提供：事件条件是一个 nested 查询，`expand("events")` 聚合是一个 nested 聚合，不指明聚合的查询会检索索引，而不是扫描日志。索引显示的是 Sink 已写入的内容：一次提交在 Sink 写入并且索引刷新之后才可检索，刷新默认为一秒。

Sink 让每个文档的访问属性保持为聚合当前的访问属性：一次提交改变了它们，Sink 就用新属性为这个聚合更早的文档盖章；访问遍历则随日志一起为这个索引盖章（[重建与重放](./replay#access-attributes)）。盖章按 ID 实时读取每个完整的文档，正如命令加载时读取快照，再把它写回，每次至多 200 个：它能写到每个写入已经返回的文档，包括还没有被刷新、尚不可检索的文档。每个文档都带着最新版本的访问属性，提交被重新读到、或盖章中途断了，也一样：Sink 查看提交之前的那个文档，提交自己的文档若已存在也一并查看；从它们断定不了更早的文档是否也带着这些属性时，就读取这段历史，给没带着的盖章。在默认的 `refresh: none` 下它不要求刷新，所以无论 Sink 还是访问遍历，都不会给处在写入负载下的索引增加刷新，检索在刷新间隔之内看到盖章，正如看到任何写入。索引不持有的版本会被当作尚未写入而略过。经由指向多个索引的别名按 ID 读取，Elasticsearch 会拒绝，所以事件别名只指向一个索引（[索引及其别名](#indices-and-aliases)）。

Sink 所用的账号在事件索引上需要：`index`（或 `write`），用于它的写入和盖章（`create_doc` 能写入，但会拒绝盖章）；`read`，用于读取提交之前的那个流、再次写入的提交自己的文档，以及要盖章的文档。它必须看到每个完整的文档，所以它在事件索引上的角色不使用字段级或文档级安全：盖章会把读到的内容写回。在 `ddl: validate` 或 `auto` 下，它还需要 `view_index_metadata` 和集群权限 `monitor`，用来读取这一对索引和它的映射、等待它的主分片；在 `auto` 下还需要 `manage`，用来连同别名一起建出这一对（只有 `create_index` 会被拒绝）。在默认的 `refresh: none` 下，它的写入和盖章不需要 `maintenance`；在 `immediate` 下它们每次都会刷新索引，因而需要它。

有一项检查无论 `refresh` 怎么设置都会刷新事件索引。节点启动时，以及启动时未能得出结论而在 Sink 首次写入之前，Sink 会把索引中最新的提交与日志比较；索引持有日志里没有的提交时（例如日志从更早的备份恢复之后），Sink 拒绝这个索引。这次刷新需要 `maintenance`（或 `manage`）。没有它，检查照样进行，但只看得到上一次刷新时的内容，可能漏掉刚写入的提交：请把它授予 Sink 所用的账号。

**被拒绝的索引隔一段时间才会再次请求。** Sink 准备不了的事件索引（缺失、与声明不符，或账号被以 `403` 拒绝）会让 Sink 的写入整批失败。Sink 在 1 秒后再次向 Elasticsearch 请求它，此后每次间隔翻倍，最长 30 秒。集群不可用时没有这样的间隔：每次重试都会再次请求。聚合会怎样，取决于节点启动以来 Sink 是否已经准备好它的索引：

- **尚未准备好**：Sink 的分区暂停等待，无论多久都不停放任何聚合。索引修好之后，它们在一分钟之内自行继续。
- **已经准备好**：这种拒绝是可恢复的失败（[异常如何分类](../guide/failures#how-a-failure-is-classified)）。每次写入在 `wow.subscription.retry.*` 的预算内重试，多个聚合失败会暂停它们的分区，直到过了 `wow.subscription.systemic.max-inferred-pause`（默认 1 分钟），此后仍然失败的聚合会停放。修好索引并不会写入停放的聚合所滞留的提交：要等它的下一次自动重试，或由人工重试（[停放的聚合](./replay#parked-aggregates)）。在 `ddl: none` 下，缺失的索引也算已经准备好，因为只有写入才会发现它缺失。索引准备好之后，写入本身遇到的 `403` 结局相同，只是每次重试都会再次请求 Elasticsearch。
- **在大于 0 的 Sink 检查点之下缺失**：索引是被删除的，无论何时发现都会暂停分区，不停放任何聚合（[索引及其别名](#indices-and-aliases)）。

每个 Sink 都作为名为 `wow.elasticsearch-sink.<aggregate>` 的订阅运行，所以它从检查点续读；它的新一代，即存储的 `sink.generation` 调到 n 之后的 `wow.elasticsearch-sink@<n>.<aggregate>`，从日志开头开始（[重建](#rebuild)）。宿主会自行启动这些 Sink，只有存储的这一项配置：对 `query.events.store` 指向的每个 Elasticsearch 存储，它把正好这些聚合的流写入该存储，不论服务是否发布它们。

**索引只增不减**：每次提交一个文档，Wow 不删除任何文档。在 `ddl: auto` 下，Wow 不声明 `number_of_shards`，因此 Elasticsearch 默认以单个主分片创建 `<name>--1`，且没有保留期限或自动滚动：事件别名只指向一个索引（[索引及其别名](#indices-and-aliases)），所以不能给它挂 ILM 滚动策略，除非提前规划分片，否则该聚合的每次提交都会落在这一个主分片上。由于具体索引的主分片数无法原地修改，高写入量的事件索引应在增长变大前规划好分片数——可以在 `ddl: validate` 下预先以所需的 `number_of_shards` 创建 `<name>--1` 及其写别名 `<name>`，或者在 `ddl: auto` 建索引前配置匹配 `[<prefix>_]wow_events__*` 的 Elasticsearch 索引模板（`number_of_shards` 不在 Wow 的布局检查范围内）。运维可以按 `commit_time`（提交时间，epoch 毫秒）清理旧提交：对别名执行 `POST /<alias>/_delete_by_query`，用 `commit_time` 上的 `range` 查询。被清理的提交从该索引服务的 `events` 查询中消失；日志仍保留它，访问属性的盖章会跳过索引中不再有的文档。Sink 的新一代会重新写入每次提交，包括被清理的那些（[重建](#rebuild)）。

## 作聚合唯一的快照存储 {#only-snapshot-store}

聚合类型自己的快照存储可以是 Elasticsearch 存储，它的日志仍在 MongoDB 或 PostgreSQL 上。这时它的状态只存一份，就在它的快照查询读取的索引里：

<!-- sample: fragment -->

```yaml
wow:
  stores:
    main: { type: mongo }
    search: { type: elasticsearch }
  log:
    store: main
  aggregates:
    "[shop.order]":
      snapshot:
        store: search
```

- **命令按 ID 从它加载。** 命令用实时 get 从索引加载状态，再从日志的存储读日志的尾部。状态读取（`GET …/state`）也这样读这个索引。无论 `refresh` 取什么，写入一返回，按 ID 就能立刻读回。
- **它的默认等待止于 Elasticsearch。** 索引包含该提交时 `snapshot` 就结束。这个类型的查询读的是同一个索引，所以 `queryable` 是同一个等待。在默认的 `refresh: none` 下，检索要在这之后的一个索引刷新间隔内才看到该提交。提交命令后重载列表的页面可能读不到它，按 ID 读取则不会：刚创建的商品立刻列出时可能不在列表里，而按 ID 读它的状态已经有了。
- **`refresh: wait-for` 为这个存储上各类型的每条命令补上这个空隙。** 每次写入都等到检索看得到才返回，所以每条按默认等待的命令都可能晚至多一个刷新间隔才得到应答。这个存储的订阅也像副本那样，每个刷新间隔至多有四个进行中的写入，每个一批（[上文](#reading-your-own-write)）。超过这个上限它就会落后，未命中状态缓存的命令要重放更长的一段日志尾部。高写入存储请保持默认的 `refresh: none`：在持续写入负载下开启 `refresh: wait-for` 会放大索引刷新和段合并开销。内部元数据（`wow_snapshot_table`）与过期标记（`markStale`）写入从不触发刷新，后台重建重写在 `refresh: wait-for` 下也不会等待刷新。跨聚合快照批次使用 Elasticsearch 的多索引 `_bulk` 端点，要求保持默认的 `rest.action.multi.allow_explicit_index: true` 设置。
- **宕机时节点退出服务。** 类型自己的快照存储不论什么类型都在命令的路径上。它持续失败达 `wow.health.stores.down-after` 后，节点即未就绪。仍到达节点的命令照样提交，加载时重放日志，但默认等待会超时（`504 wow.wait.timeout`，结果为已提交）。加载最多等待 `wow.snapshot.load-timeout`（默认 2 秒）取得快照：完全不应答的存储（被暂停，或连接已断开）让每条命令多花这么久外加一次重放，命令随即交还它在节点上限中的名额。连续三次加载失败或超时，或者存储的健康探测失败后，它的加载就被跳过：命令不再调用这个存储，立即重放日志，直到某次加载或探测（每 `wow.node.sample-interval`，10 秒）再次应答。节点的健康仍只看探测，与之前相同。加载的请求在客户端中继续运行，直到服务器应答，或客户端自己的响应超时将其结束（[服务器不再应答](#a-server-that-stops-answering)）。状态读取应答 `503 wow.storage.unavailable`。每次失败的加载都计入 `wow.store.fallbacks`（`snapshot-load`，原因为 `failed`，在超时时放弃的为 `timed-out`，被跳过的为 `skipped`），只有第一次记为 warning 日志；加载被跳过时另记一条 warning，恢复时记一条 `INFO`。这个存储的订阅暂停，Elasticsearch 恢复后再追上。命令不能依赖 Elasticsearch 的类型，把快照留在日志的数据库上，另在 Elasticsearch 上加一份副本，它宕机时只是检索停下（[选择存储](./choosing-storage#elasticsearch-is-never-the-log)）。

- **索引拒绝的状态会让它的聚合停放。** 状态的映射没有动态字段，所以新字段或其他类型的值只是不被索引。索引仍然拒绝的文档会让这个聚合在该存储的订阅中立即停放，每种存储对它永远存不下的快照都这样处理（[停放的聚合](./replay#parked-aggregates)）。对 Elasticsearch，是映射里是值的地方出现对象或反过来、映射为 `nested` 的字段中合计超过 10,000 个对象，聚合保有的每个调度也算一个（Elasticsearch 默认的 `index.mapping.nested_objects.limit`；运维可以在索引上调高这项设置，它不在 Wow 的布局检查范围内），或访问属性多到索引的字段上限容不下（[见上文](#field-limit)）；对 MongoDB，是超过 16 MiB 文档上限或 BSON 存不下的状态；对 PostgreSQL，是它作为数据拒绝的值。Elasticsearch 是这个聚合唯一的快照存储，所以此后它不再有更新的快照：
  - 它的命令照样提交，默认等待以失败结束（`wow.subscription.parked`）；
  - 未命中状态缓存的命令从最后写入的快照重放它的日志，没有快照时从头重放；
  - 它的状态读取应答那个快照，没有时应答重放的日志，列表显示那个快照或者没有它。

  修正状态或映射后，重试停放的条目。
- **PostgreSQL 日志会失去它的快路径。** 只有类型的日志、快照和检查点都在同一个 PostgreSQL 存储上时，命令才能在一次往返中读出快照及其后的日志尾部。也只有这时，快照订阅的写入才不必等待自己的 WAL 刷盘就提交，因为其后保存的检查点覆盖了它们。一次往返只是分出去的那个类型失去；不必等待的写入则是上下文的每个类型都失去，只把查询副本放到 Elasticsearch 也一样（[被覆盖的快照](./postgresql#covered-snapshots)）。MongoDB 日志两者都没有，所以什么也不失去。
## 存储组合 {#store-combinations}

每个聚合类型各自选择存储：日志在 PostgreSQL 或 MongoDB 上，快照在那里或在 Elasticsearch 上（`wow.log.store`、`wow.snapshot.store`，以及聚合的 `log.store` 和 `snapshot.store`），快照的副本和事件检索在 Elasticsearch 上，如上面的示例所设。由此有两点：

- **命令和状态读取留在聚合自己的存储上。** 命令从聚合的快照存储和其后的日志加载状态，状态读取（`GET …/state`）按 ID 读取这个存储，所以两者都不必等待 Elasticsearch 的刷新。每个快照存储由它自己的一个订阅从日志写入，无论它保存某个类型自己的快照还是一份副本：默认快照存储（`wow.snapshot.store`，否则为日志的存储）是 `wow.snapshot`，其余每个是 `wow.snapshot:<store>`。它只保留收到的最高版本（除非已标过时的超前快照被退回以匹配已恢复的日志），所以副本只会落后，并且可以重建。宿主只拒绝把 Elasticsearch 作为日志存储，并指出相应的配置项。
- **事件查询跟随 Sink。** 聚合的 `query.events.store` 指向该存储后，它的 `events` 查询读取 Elasticsearch，因此看到的是 Sink 已写入的内容：提交在提交后不久才可检索，而不是立即可检索。它的快照可以留在日志的存储上，两项设置相互独立。

## 重建 {#rebuild}

两种副本都来自日志。快照索引通过重建聚合的快照来重写（[重建与重放](./replay)）。被删除的快照索引是在记录之下被删除的表，任何重建都不向它写入：提高它的代数（`snapshot.generation`，查询副本用 `query.snapshot.generation`）会重新建出它，并从日志开头填充它（[在记录之下被删除的快照表](./replay#fill-it-again-raise-its-generation)）；`ddl: none` 下由你[按这个顺序](./replay#fill-it-again-under-ddl-none)建出它。事件索引由它的 Sink 的新一代重新填充，新一代从日志开头开始：

1. 等到该 Sink 所写的聚合没有一个的 `wow.access.walk.pending` 为 `1`。等不了时，先停下所有节点，在第 4 步把它们全部启动，不要滚动重启；如果遍历期间运行过更旧访问模式的节点，同时提高访问修订号（[访问属性](./replay#access-attributes)）。
2. 清空索引：删除它的具体索引 `<name>--1`，因为 Elasticsearch 不经由别名删除索引。若保留文档就重放，每次写入都可能重新读取聚合的整段历史。
3. 把 `wow.stores.<name>.sink.generation` 设为运行过的最高代数加一（默认是 1，所以第一次调高是调到 2）。对于由该存储的 Sink 写入的聚合，每个 `wow.subscriptions.[…wow.elasticsearch-sink.<aggregate>]` 或 `wow.subscriptions.[…wow.elasticsearch-sink@<old>.<aggregate>]` 配置项也要一起改名为新一代的名字（`wow.elasticsearch-sink@<new>.<aggregate>`）：留在旧名字下的配置项会让启动被拒绝。
4. 滚动重启节点。

Sink 随后作为新的订阅 `wow.elasticsearch-sink@<n>.<aggregate>` 运行，该存储的 Sink 写入的每个聚合一个，各自从日志开头写起；在 `ddl: auto` 下，Sink 在启动时保存任何检查点之前重新建出这一对；在 `ddl: validate` 下，滚动重启节点前须先建出替代的具体索引 `<name>--1` 及其写别名 `<name>`（新一代的检查点从 0 开始，启动会拒绝缺失的事件索引）。代数只能调高：调低会续用那一代的检查点，已删除的不会再写。节点滚动期间新旧两代都在写，这无害，因为一个提交的文档只有一个 id。旧一代的检查点留着，它停放的条目也留着：每个节点首次启动时以旧名字告警它们，`GET /wow/ops/subscriptions` 把它们列为 `orphans`（[改名与回卷](./ops-console#rename-and-rewind)）。这些停放条目属于已清空的目标：在 ops 控制台里跳过它们。调低代数，较高的那一代也会这样显示为遗留，这正是代数只能调高的原因。 两者都不需要自己的备份（[备份与恢复](./backup)）。

原地重建用一次搜索找出属于其他认领纪元或标为过时的快照，而搜索只看得到刷新之后可搜索的写入。所以它每一次从第一个快照起的扫描都会先刷新快照索引再读取，不论 `refresh` 怎么设置：它要看到的写入可能来自另一个节点、另一种 `refresh`（例如在切换认领的同时设置 `wait-for` 的滚动升级）。它列出在它之前已返回的每一次写入，扫描的后续各页至少读到那次刷新使之可搜索的内容。这意味着表重建期间每次从头扫描刷新一次索引（启动快照审计从第一页扫描 `committedAfter` 时也刷新一次）：一次运行没有游标而开始时，以及为收尾重新发起完整扫描时。刷新需要快照索引上的索引权限 `maintenance`（或 `manage`），正如 `wait-for` 或 `immediate` 下的批量写入（`_bulk`）本来就需要它：把它授予存储所用的账号。刷新被拒绝时，重建或审计的这次运行会失败，并写明索引和所需权限；在授予权限之前，这张表保持重建中（审计期间为 `unknown`）。

## 从 9.x 而来 {#from-9-x}

9.x 的 Elasticsearch 事件存储不是迁移的来源：`migrate-data` 只读取 9.x 的 MongoDB 事件存储，所以先在 9.x 之内把事件流移到 MongoDB（[迁移数据](../migrate/data)）。9.x 的索引也不会被读取。为 Wow 10 设置它自己的 `index-prefix` 或集群：日志迁移之后，快照从日志写出，从头启动的事件检索 Sink 会填充事件索引。
