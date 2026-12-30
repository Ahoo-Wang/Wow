---
title: migrate-data 命令行
description: migrate-data 工具的命令、选项、退出码、配置文件、迁移映射文件和检查点文件。
outline: deep
---

# migrate-data 命令行

`migrate-data` 把 9.x 服务的数据搬进 V10。本页列出它读取的一切和它做的一切；步骤见[迁移数据](../migrate/data)。

## 运行 {#running}

在你要迁移到的那个 Wow 版本的检出目录里：

```bash
./gradlew :migrate-data:run --args="<command> --config <file> [options]"
```

或者用该版本的镜像 `ahoowang/wow-migrate-data:<version>`（也在 `ghcr.io/ahoo-wang/` 和 `registry.cn-shanghai.aliyuncs.com/ahoo/` 上），它的入口就是命令行：

```bash
docker run --rm -v /path/to/migration:/config:ro -e WOW_PG_PASSWORD \
  ahoowang/wow-migrate-data:<version> <command> --config /config/migrate-data.json [options]
```

它读取 9.x 的 MongoDB 事件存储，写入 PostgreSQL 或 MongoDB 上的 V10 日志。

镜像里只有工具本身，运行在 JDK 25 上。把这些挂载进去：

- 配置文件和映射文件；
- 服务的类（`classpath`）；
- 检查点文件可写的位置，或者把检查点保存在目标里。

它以用户 10001 运行。堆是容器内存上限的 75%，`OutOfMemoryError` 会结束进程（`JAVA_OPTS=-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError`）；你自己设置的 `JAVA_OPTS` 会替换它。在 Kubernetes 上，[`deploy/migrate-data`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/migrate-data) 把每个命令作为 Job 运行在存储旁边（[在存储旁边运行](../migrate/data#run-it-next-to-the-stores)）。

`migrate-data --help` 打印用法并以 `0` 退出。

## 命令 {#commands}

| 命令 | 选项 | 做什么 |
| --- | --- | --- |
| `draft-map` | `--out <file>`、`--force`、`--dry-run` | 根据 9.x 存储里的名字和 V10 的 Manifest 起草映射文件，并把它匹配不上的列为例外：见[起草映射文件](#draft-the-map)。 |
| `check` | `--decode` | 对照 9.x 存储和 V10 的 Manifest 检查映射文件。随后读取已映射聚合的每条流，像 `import` 那样转换，指出每条无法转换的流，例如任一目标上超过 2,048 UTF-8 字节的 `ownerId` 或 `spaceId`，或目标是 PostgreSQL 时，文本里含 `\u0000`、或者几个 ID 合起来太长、索引放不下的流（[检查映射文件](../migrate/data#_2-check-the-map)）。它还会读取每个预留键和每个未解决的执行，遇到读不出的就指名停下，并对 `import` 会略过的逐个告警，给出原因。不写任何东西。 |
| `import` | `--dry-run`、`--restart` 或 `--final`、`--snapshots`、`--overwrite-compensation` | 先检查，然后导入每个已映射的 9.x 聚合，再导入预留键和未解决的补偿执行，从检查点续做。接着之前某次导入的检查点运行时，不论那次做没做完，都会把它开始之后 9.x 提交的事件流也导进来。 |
| `tail` | `--once` | 追踪 9.x 在导入之后提交的内容，直到被停止。它先对照 Manifest 检查映射的目标，有问题时拒绝启动，什么也不写。 |
| `compare` | `--sample <percent>`、`--restart` | 把每个 9.x 快照与 V10 在快照版本上从日志重建的状态比较，检查日志持有导入以来 9.x 提交的每一条流（追尾还跟着 9.x 时，到它读到的位置为止），然后比较预留和停放的条目。比对不了的实例（9.x 快照读不出来、V10 状态重建不出来，或者状态无法比较）打印为 `FAILED`，不参与比对；比对继续进行，所有聚合比对完之后命令以失败结束。完整比对完成之后，只再次比对之后两侧有变化的实例、曾有差异的实例和失败的实例，否则完整比对并说明原因（[比对](../migrate/data#_5-compare)）。 |
| `snapshot` | `--restart` | 为每个导入的聚合写入它最后一个版本的 V10 快照，并用状态的访问属性为它的历史盖章；某个 V10 类型的快照全部无失败地写完时，记下它的访问遍历（[访问属性](../migrate/data#_7-the-access-attributes)）。写不了快照的实例（状态无法重建，或者快照被存储拒绝，比如超出大小上限）逐个打印出来并继续，遍历完所有聚合后失败并列出它们；下次运行先写这些实例。当前修订号事件里有 V10 模型中没有任何类读取的字段时，快照仍会写入并标为不完整，不会让运行失败：每个聚合用一行 `WARNING` 给出数量和字段（后续追赶运行若表中仍有早先留下的待重建行，也会按类型告警），快照表一直处于重建中，声明了 `@Access` 属性的类型不从这些快照推导属性，它的访问遍历也不登记完成（若先前干净的运行已登记遍历完成，则告警提示未盖章流留待 `wow.access` 补盖）。一次遍历完成之后，只为这些实例和 V10 日志之后变化的实例写快照（[写入快照](../migrate/data#_6-write-the-snapshots)）。 |
| `export` | `--dry-run`、`--restart` | 为回滚把 V10 在切换之后写入的流写回 9.x 存储；拒绝带有 V10 独有类型的流。 |

| 选项 | 含义 |
| --- | --- |
| `--config <file>` | 配置文件。每个命令都必须指定。 |
| `--decode` | 映射检查通过后，`check` 用服务的 V10 模型（配置中的 `classpath`）读取已映射聚合的每个 9.x 事件，与服务加载聚合时的读法相同，包括升级函数。每个读不出的事件打印一行 `PROBLEM decode:`，给出它的 9.x 类型和修订版本、所在事件流和原因，然后继续，最后按类型给出计数。在聚合的计数之后，按 9.x 事件类型及类别（当前修订号未读字段、`@Upgrade` 残留字段，或直接映射到 `wow.lifecycle.*` 事件的多余字段）各打印一行 `PROBLEM decode:`，每类按名称最多列出 128 个字段。只要有一个事件读不出，或有一个字段既没有属性读取、未在 `@Upgrade` 中移除，也没有在它的类上用 `@JsonIgnoreProperties` 点名，检查就失败（[V10 不读取的字段](../migrate/data#_2-check-the-map)）。无法转换的流也会打印出来，与不带 `--decode` 时一样。遇到缺少导入所需字段，或者 9.x 写文本之处不是文本的流，则继续检查下一个实例。 |
| `--dry-run` | `import` 读取并转换每条流，但不写入，也不保存检查点；`export` 扫描并打印它的结论，但不写入；`draft-map` 打印草稿，不写入。 |
| `--out <file>` | `draft-map` 把草稿写到这里，而不是配置里指定的映射文件。 |
| `--restart` | 忽略上一轮停在哪里，从第一个实例重新遍历每个实例。与 `import` 一起用，就是 9.x 停止写入之后最后那一次完整遍历；它还会对账之前导入的预留键和停放的条目。日志里已有的流按当时的转换结果跳过：导入之后的映射改动只会作用于全新的目标（[迁移数据](../migrate/data#_4-import)）。与 `compare` 一起用时，对导入的流的检查也从每个导入的开始重新读。针对与检查点所写不同的存储时，任何命令的 `--restart` 都会重新开始检查点，丢弃每个命令的进度；目标不同时，还会忘掉在另一个目标中记录的键（[检查点](#the-stores-they-were-made-against)）。 |
| `--final` | 9.x 停止写入后 `import` 更短的最后一次遍历，用于追尾一直追到 9.x 停止的情况：从追尾的检查点跑一轮追尾，并往前多读 `final.lookbackMillis`，然后从头重新遍历预留键和补偿执行。如果某个聚合的导入没有完成，或者它的追尾最后一轮结束时距命令启动已超过 `final.maxTailAgeMillis`，它会拒绝执行，什么都不写；这时运行 `import --restart`。不能与 `--restart` 或 `--dry-run` 一起使用。 |
| `--snapshots` | 在 `import` 之后运行 `snapshot`。 |
| `--overwrite-compensation` | 当目标的失败台账已有 V10 活动或操作员标记（可恢复标记、重试策略、重试/跳过请求，或 V10 已调度、重试、停放过条目）时，放行默认拒绝，显式覆写已导入的补偿条目。 |
| `--once` | `tail` 跑一轮就结束。 |
| `--sample <percent>` | `compare` 只比对这个比例的实例，按租户和 ID 的哈希挑选，所以每次运行比对的都是同一批；未排除的读不出的 9.x 快照无论采样比例如何仍会报告。换一个比例会重新开始比对。 |
| `--force` | `draft-map` 整体替换已有的映射文件：崩溃时留下的要么是旧文件，要么是新文件，不会是写了一半的文件。 |

每个词要么是命令接受的选项，要么是 `--config`、`--out` 或 `--sample` 之后的值。其他任何词（如 `-dry-run` 或 `dry-run`）、缺少值的选项，以及给了两个值的选项，都属于用法错误：命令什么都不会打开。

### 退出码 {#exit-codes}

| 代码 | 含义 |
| --- | --- |
| `0` | 完成。 |
| `1` | 失败：检查未通过、某一步停下了、`import --final` 拒绝执行，或者 `compare` 或 `snapshot` 有实例失败，已写明并越过它；工具读不了的配置，以及工具自身的任何故障，也是这个退出码。 |
| `2` | 用法错误。 |
| `3` | 不是工具给出的：JVM 因 `OutOfMemoryError` 结束了它，用的是镜像设置的 `-XX:+ExitOnOutOfMemoryError`。再运行一次即可，它会从检查点续做。 |
| `4` | `compare` 发现了差异，在这次运行中，或在它续做的之前的运行中，或者发现了日志没有持有的一条 9.x 提交的流；或者在 `export` 之后，9.x 和 V10 持有的某个聚合的流数量不同。 |
| `143`、`130` | 不是工具的：JVM 对停止信号（`SIGTERM` 或 Ctrl-C）给出的退出码，此时运行已在记录检查点之处停下（`STOPPED`），或者 `tail` 在一轮之后停下。再运行一次即可：它从检查点继续。 |
| `5` | 某个存储或网络不可用或超时：连接断开或被拒绝、超时、驱动无法连上存储，或因此结果未知的追加。再运行一次即可，它会从检查点续做。 |

### 输出 {#output}

需要关注的行以一个标记开头：

| 标记 | 含义 |
| --- | --- |
| `PROBLEM` | 检查发现了会阻止导入的问题，或者带 `--decode` 时，V10 模型读不出的 9.x 事件，或事件中没有任何类读取的字段；或者 `tail` 对映射目标的检查发现了会阻止追尾的问题。 |
| `FAILED` | 某一步停下了，并给出原因；或者 `import --final` 拒绝了某个聚合（它的导入没有完成，或者它的追尾没有一直追到 9.x 停止），并且什么都没写；或者 `snapshot` 无法写入某个实例的快照；或者 `compare` 无法比对某个实例：它的 9.x 快照读不出来，或者它的 V10 状态重建不出来、无法比较。单个实例绝不会在不写明它的情况下结束一次运行：按顺序复制历史的 `import`、`tail` 和 `export` 停在读不了或写不了的实例处，检查点留在它之前；`check --decode`、`compare` 和 `snapshot` 越过它继续，所有聚合处理完之后失败。不属于实例的失败（存储的失败，V10 存储拒绝该记录、9.x 快照读不出这两种除外）会在它写明的实例处结束运行：`FAILED the run stopped at …, a failure not of the instance: …`。 |
| `STOPPED` | 停止信号（`SIGTERM`、Ctrl-C）让运行停在某一遍处理完一页并记录检查点之处：它停在哪里，下一次运行从哪里继续。`import`、`snapshot` 和 `export` 从那里继续，`compare` 的状态比对（完整比对或再次比对）也是如此（再次比对中不同或失败的实例超过 1000 个之后，或者有失败实例的 ID 含 `\u0000` 时，不再按页记录，从最后记录的一页继续）；同时处理多页的一遍（导入的各个区间、导出的各个分区）会重复它当时在处理的几页。`compare` 对导入的流、预留键和停放条目的检查在完成之前不记录位置，所以下一次 `compare` 会从头再查一遍；`snapshot` 的追赶只在结束时记录一次，并在那里停下。再次给出 `--restart` 时，命令从头开始；停下的 `import --restart` 或 `import --final` 要按原样再运行一次，因为普通的 `import` 只会续做那一遍。`export` 的扫描和计数、`draft-map`，以及 `check` 为映射文件所做的读取不会停下；`check` 对 9.x 流的读取，以及 `import` 在导入某个聚合第一条流之前的读取，会在处理完一页后停下，不记录位置，所以下一次运行从头再读。演练（dry run）什么都不记录。进程以信号的退出码结束，和停下的 `tail` 一样；`tail` 在当前一轮结束后停下（`Tail stopped.`）。 |
| `WARNING` | 检查发现了不阻止导入的问题，例如没有被用到的映射；或者 `snapshot` 写入了不完整的快照（当前修订号事件含未读字段：给出数量和字段）、发现快照表中仍留有待重建的快照，或在已完成的访问遍历上留下了需由 `wow.access` 补盖的未盖章流。 |
| `DIFFERS` | `compare` 发现了差异：状态、预留或停放的条目。 |
| `MISSING` | `compare` 发现一条导入以来 9.x 提交的流（追尾还跟着 9.x 时，只到它读到的位置之前），日志没有在它的版本上以它的命令持有它。 |
| `UNRESOLVED` | 某个预留键或补偿执行无法安置，没有导入。 |
| `RELEASED` | 之前导入的某个预留被释放了，因为 9.x 不再确认它属于那个所有者。 |
| `RESOLVED` | 之前导入的某个停放条目被标为已解决，因为它对应的 9.x 执行已经解决。 |
| `REFUSED` | `export` 发现一条 9.x 容纳不了的流：没有任何 9.x 聚合映射到的聚合、由多个 9.x 聚合合并映射到的聚合、超出映射文件修订号的事件，或者 BSON `Decimal128` 无法精确表示的小数（超过 34 位有效数字，或指数超出 `[-6176, 6111]`）。不导出任何东西。 |
| `CONFLICT` | `export` 发现一条 9.x 在同一版本上持有、但命令或租户不同的流。不导出任何东西。 |
| `VERDICT` | `export` 对一个上下文的结论，每次运行都会打印（包括 `--dry-run`）：切回、导出 N 条流、自某个时间起无法通过导出回滚，或者因为 9.x 在切换之后被写入而无法通过导出回滚。 |
| `EQUAL`、`DIFFERS` | 在 `export` 之后，9.x 持有的某个聚合的流是否与 V10 一样多，映射排除的实例不计在内。 |
| `UNMATCHED`、`AMBIGUOUS`、`UNSOURCED`、`RENAMED`、`REVIEW` | `draft-map` 的例外，也写进草稿：见[起草映射文件](#draft-the-map)。 |
| `CUTOVER` | 每一轮之后（`import`、`import --restart`、`import --final`、`tail` 的每一轮），导入的历史在某个上下文日志的每个分区里在哪里结束：切换点，记在导入追加的、或发现之前某次运行已追加的最后一条流上，绝不记在 V10 在它之后的提交上。什么也没导入的运行让它保持原处。 |

## 配置文件 {#configuration-file}

一个 JSON 文件。相对路径相对于该文件所在目录解析。写作 `env:NAME` 的连接字符串从环境变量 `NAME` 读取：`source.uri`、`source.database`、`target.jdbcUrl`、`target.username`、`target.password`、`target.uri`、`target.database`、`compensation.uri` 和 `compensation.database`。其他值都按原样读取，写作 `env:NAME` 的（例如路径）会被拒绝，`partitions` 或 `tenants` 中这样写的键也一样。工具没有定义的属性会被拒绝。

<!-- sample: migration/migrate-data/src/test/resources/docs/migrate-data.json -->

```json
{
  "map": "migration-map.json",
  "manifests": ["../order-service/build/wow/manifest.json"],
  "checkpoint": "migrate-data.checkpoint.json",
  "source": {
    "uri": "mongodb://mongo-9x:27017",
    "database": "order_db"
  },
  "target": {
    "type": "postgres",
    "jdbcUrl": "jdbc:postgresql://postgres:5432/wow",
    "username": "wow",
    "password": "env:WOW_PG_PASSWORD",
    "poolSize": 16
  },
  "partitions": { "example": 64 },
  "classpath": ["../order-service/build/install/order-service/lib"],
  "compensation": {
    "database": "compensation_db",
    "service": "order-service"
  }
}
```

| 属性 | 默认值 | 含义 |
| --- | --- | --- |
| `map` | 必填 | 迁移映射文件。 |
| `manifests` | 来自 classpath | 流要去往的各服务合并后的 V10 Manifest。不写时，工具按每个 `classpath` 条目，从其中服务模块的片段组装该服务的 Manifest，与服务的节点启动时所做的相同。映射导入的某个上下文不在任何条目里时失败，并给出这些上下文。 |
| `checkpoint` | `migrate-data.checkpoint.json` | 检查点文件；或者 `target:<name>`，把检查点以该名字保存在 V10 目标里（名字由字母、数字、`.`、`_` 和 `-` 组成，最多 128 个字符）：见[检查点](#checkpoints)。 |
| `source.uri`、`source.database` | 必填 | 9.x 的 MongoDB 事件存储。数据库中没有任何事件流时，`draft-map` 和 `check` 失败并给出该数据库的名字：名字拼错时读到的是一个空存储。`env:` 引用的变量未设置时，在任何连接之前就会失败，并给出变量名。 |
| `source.createCommitTimeIndex` | `false` | 允许 `tail` 在每个事件流集合上创建它需要的 `(createTime, _id)` 索引，这会写入 9.x 存储。否则没有索引时它拒绝启动，并打印创建命令。`check` 会对每个缺少该索引的已映射集合发出警告，但不创建任何索引。 |
| `target.type` | 必填 | `postgres` 或 `mongo`。 |
| `target.jdbcUrl`、`target.username`、`target.password` | | PostgreSQL 目标。 |
| `target.poolSize` | `16` | 连接 PostgreSQL 目标的最大连接数。 |
| `target.uri`、`target.database` | | MongoDB 目标：副本集，或分片集群的 `mongos` 路由（[分片的 MongoDB](../migrate/data#a-sharded-mongodb)）。 |
| `target.ddl` | `auto` | MongoDB 目标的存储如何管理它们的集合和索引，与节点的 `wow.ddl` 相同：`auto` 创建缺少的，`validate` 只检查它们存在，`none` 两者都不做。拒绝时运行以 `FAILED` 和存储给出的文字结束，写出缺少的或以其他格式记录的东西。在 `none` 下没有谁会创建索引，存储对缺少唯一键的集合（其中包括日志的唯一键，它让重跑不会把任何东西写两遍）的第一次写入会被拒绝，并写明集合和键（[MongoDB](../operate/mongodb#the-collections)）。工具自己的检查点集合遵循同样的三种含义：`wow_migrate_checkpoint`，以及带有索引 `wow_migrate_imported_key_by_name`（`{checkpoint: 1, prepare_key: 1, _id: 1}`）的 `wow_migrate_imported_key`。每次写检查点的运行都会用到它们，检查点保存在文件中时也是如此，因为目标的标识记录在 `wow_migrate_checkpoint` 中（[检查点](#the-stores-they-were-made-against)）。在 `validate` 下创建两者，在 `none` 下至少创建 `wow_migrate_checkpoint`，再进行这样的运行：缺少的会被拒绝，并写出名字。 |
| `target.sharding` | `auto` | MongoDB 目标的存储是否在 `mongos` 上给它们创建的集合分片，与节点的 `wow.mongo.sharding` 相同：`auto` 按后端的键分片，`none` 不分片，留给运维。只有 `auto` 与 `ddl: auto` 一起时才会创建并分片。 |
| `partitions` | | 每个 V10 上下文的分区数，必须与服务自己的相同。 |
| `tenants` | | 服务固定了租户的每个 V10 聚合类型，`"<context>.<aggregate>": "<tenant>"`，与宿主的 `wow.aggregates.[<context>.<aggregate>].tenant` 所写相同：从那里抄过来，因为工具不读宿主的配置。这种类型的实例若在别的租户里，`check` 失败，`import` 拒绝它的流（[检查映射文件](../migrate/data#_2-check-the-map)）。名字不是 Manifest 里的聚合类型，或者租户为空，任何命令都会失败，说法与宿主拒绝它时相同。 |
| `classpath` | 工具自己的类路径 | 服务的 V10 领域模块，每项是一个 jar，或者一个包含类或 jar 的目录，例如服务发行包的 `lib`。`compare` 和 `snapshot` 用它们的模型重建状态，`check --decode` 用它们读取 9.x 事件，不写 `manifests` 时 Manifest 也来自它们。工具不运行任何决定函数，所以模型需要的依赖中，接口用替身代替，`java.time.Clock` 或 `java.time.ZoneId` 给系统的 UTC 时钟或时区。模型需要其他类的依赖时失败并给出类名：在模型中改为接收接口。 |
| `compensation.database` | | 9.x 补偿服务的数据库。不配置 `compensation` 时，不读取补偿服务的任何内容。 |
| `compensation.uri` | 与来源相同 | 该数据库所在的服务器。 |
| `compensation.service` | | 接收未解决执行的 V10 服务，其失败台账会收到它们：填它的 `wow.service` 或 `spring.application.name`，须是节点能用的名字（字母、数字、`.`、`_` 与 `-`，以字母或数字开头，至多 253 个字符），否则被拒绝。 |
| `pageSize` | `500` | 两个检查点之间导入的实例数，这些实例连同它们的流在一次扫描中读出，每页最多按每个实例十条流计：实例较大时一页的实例更少。也是追尾一次读取的流数，以及预留键导入一次读取的 9.x 键数：其检查点记录遍历开始时的页大小，因此以另一页大小续跑时仍能找到中断页已记录的键。 |
| `streamBatch` | `200` | 一页只读到一部分的实例，其余的流每次从 9.x 存储读取的条数。 |
| `concurrency` | `8` | 全量导入的一页同时分成多少组追加：每组由完整的实例组成，是对日志的一次调用（组提交），最多 1000 条流。也是追尾同时导入的实例数。组数更多需要更大的 `target.poolSize`，但在 50 万订单的基准中，16 组和 32 组都比 8 组慢：每次组提交在 PostgreSQL 上等得更久。 |
| `readParallelism` | `2` | 全量导入同时遍历的 id 区间数，每个区间是对 9.x 存储的一次独立扫描。对流的检查，无论带不带 `--decode`，也按同样多的区间遍历。区间在导入首次开始时按从存储中采样的 id 划分，并保留到导入完成。每多一个区间，9.x 在服务生产的同时就多一个扫描。在 50 万订单的基准中，2 个区间比 1 个快 7% 到 16%，8 个区间再快 3% 到 4%；9.x 的 MongoDB 用了 0.47 个 CPU 核（1 个区间时 0.44），操作速率相同；一个像 9.x 处理命令那样读取单个订单的流的探测查询，其 p99 从 1 个区间时的 13–22 ms 升到 2 个区间时的 47–70 ms、8 个区间时的 87–103 ms（存储和工具共用一台机器）。双跑期间保持 2，9.x 的延迟预算紧张时用 1；9.x 停止后可到 8（[导入](../migrate/data#_4-import)）。 |
| `lookbackMillis` | `300000` | 追尾在它读到的最后提交时间之前，再往回扫描多远；如果按工具的时钟，上一轮开始得更早，就从那时往回算：9.x 某个节点的时钟走快、时间戳超前的流，不会让追尾越过 9.x 在此期间提交的内容。每一轮读到它开始时最新提交的那条流为止，所以一条流在提交时间之后这个窗口内变为可见，就会被读到：把它设得大于 9.x 各节点的时钟偏差加上 9.x 最慢的一次提交。 |
| `pollIntervalMillis` | `1000` | 两轮追尾之间的间隔。 |
| `final.lookbackMillis` | `60000` | `import --final` 在追尾的检查点之前再往回读多远。它覆盖 9.x 各节点的时钟偏差，以及 9.x 停止时仍在途的提交，这些提交的提交时间在写入可见之前就已确定。把它设为实测时钟偏差与 9.x 最慢一次提交两者中较大者的两倍。 |
| `final.maxTailAgeMillis` | `600000` | `import --final` 启动时，追尾的最后一轮最多可以已经结束多久，才会被接受。命令启动之后自己花的时间（检查，以及等待检查点的租约）不计入。 |

如果一个服务的各聚合把日志放在不同的 V10 存储里，就按存储分别运行一次，每次使用一份只含该存储所存聚合的映射文件，并排除其余聚合（`excluded`）。

## 映射文件 {#the-map}

`migration-map.json`（格式 1）记录每个 9.x 名字和形状怎样变成 V10 的名字和形状。`wow-migrate` Skill 在改写源码时写出它；工具在写入任何东西之前检查它。格式没有定义的属性会被拒绝。

<!-- sample: migration/migrate-data/src/test/resources/docs/migration-map.json -->

```json
{
  "format": 1,
  "headers": { "app_id": "app_id" },
  "aggregates": [
    {
      "from": "order-service.order",
      "to": "example.order",
      "commands": [
        { "from": "create_order", "to": "CreateOrder" },
        { "from": "pay_order", "to": "PayOrder" },
        { "from": "default_apply_resource_tags", "to": "TagOrder" }
      ],
      "events": [
        {
          "from": "order_created",
          "fromRevision": "0.0.1",
          "to": "OrderCreated",
          "toRevision": 1,
          "upgrade": "upgradeOrderCreatedFrom1"
        },
        { "from": "order_paid", "to": "OrderPaid" },
        {
          "from": "owner_transferred",
          "to": "wow.lifecycle.OwnerTransferred",
          "fields": { "toOwnerId": "ownerId" }
        },
        { "from": "default_resource_tags_applied", "to": "OrderTagged", "tags": true },
        { "from": "order_archived", "to": "OrderArchived", "retire": true },
        { "from": "order_noted", "drop": true }
      ],
      "state": {
        "fields": { "orderStatus": "status" },
        "ignore": ["payable"]
      },
      "reservations": [
        { "from": "order_no", "namespace": "order.no", "tenancy": "SYSTEM", "ownerId": "orderId" }
      ],
      "tags": [
        { "key": "region", "to": "region" },
        { "key": "team", "to": "teams" },
        { "key": "channel", "to": "channel", "source": "DERIVED" },
        { "key": "legacy", "reason": "No access policy reads it: 9.x set it for a report retired in 2024" }
      ]
    }
  ],
  "subscriptions": [
    { "from": "order-service.OrderSaga", "functions": { "onEvent": "onOrderCreated" } },
    { "from": "order-service.OrderProjector", "to": "OrderReports" }
  ],
  "excluded": [
    { "aggregate": "order-service.audit", "reason": "The audit service's V10 store takes it" },
    { "aggregate": "order-service.order", "stream": "(empty)", "reason": "A 9.x defect: an order stored without an id" }
  ]
}
```

不带点的 V10 名字是聚合命名空间里的简单名（`OrderCreated` 即 `example.order.OrderCreated`）；带点的是完整名，例如 `wow.lifecycle.OwnerTransferred`。

### 顶层 {#top-level}

| 属性 | 含义 |
| --- | --- |
| `format` | `1`。 |
| `aggregates` | 每个 9.x 聚合一项；见下文。同一个 9.x 聚合有两项的映射文件会被拒绝，因为每个命令都只会读其中一项，另一项无人读取。 |
| `headers` | 作为请求事实保留的 9.x 流请求头，9.x 键对应 V10 名字，每个 9.x 键对应一个自己的名字：两个键改名为同一个名字会被拒绝，因为同时记录两者的流只会保留一个值。其他请求头都被丢弃；存储里有的，除框架请求头外，检查逐个警告，并给出记录它的事件流条数。9.x 框架请求头（`trace_id`、`upstream_id`、`upstream_name`、`command_operator`、`local_first`、等待请求头）不能列出：它们各自变成单独的字段，或被丢弃。较早的 9.x 用点号写这些请求头（`trace.id`、`upstream.id`、`upstream.name`、`command.operator`、`command.wait.*`），读作同样的请求头；它的一些流只用 `command.name` 记录命令名。 |
| `subscriptions` | 有未解决补偿执行的 9.x 处理器，映射到 V10 订阅；见下文。 |
| `exceptions` | `draft-map` 匹配不上的内容，每行一项，由人解决后删除。检查会把它仍然找到的每一行作为警告打印出来。 |
| `excluded` | 映射文件有意不迁移的 9.x 聚合（`aggregate`，`contextName.aggregateName`）和 `PrepareKey`（`prepareKey`），每项都要给出 `reason`（必填）。同时写有 `aggregate` 和 `stream` 的项只排除该聚合的一个实例的事件流，以其 9.x 聚合 ID 命名，覆盖所有租户：用于 V10 无法接收的实例，例如 ID 被 V10 拒绝的实例（见下文）。检查把每一项连同原因作为警告打印，而不是失败；既被映射又被排除、或被排除两次的项会使检查失败，存储中没有的项是警告，所属聚合未被映射文件导入的实例事件流也是警告。`import`、`snapshot` 和 `compare` 都不读取其中任何一项；被排除的实例什么都不导入：既不导入它的事件流，也不导入它拥有的预留键或它上面的补偿执行，每一项都以 `UNRESOLVED` 打印，并给出该项的原因。`draft-map` 从不写入它。 |

V10 拒绝一些 9.x 曾接受的 ID：

- 空的聚合 ID（或根本没有），以及空白 ID；
- `(none)`，即 V10 给尚未由准入分配聚合 ID 的请求所用的 ID；
- 准入拒绝的每个 ID，按准入自己使用的规则（[聚合 ID](./http#aggregate-ids)）：长于 256 个字符的 ID、含控制字符（`\u0000` 到 `\u001f`、`\u007f` 到 `\u009f`）的 ID、两端有空白的 ID、`.` 或 `..`、含 `/`、`;` 或 `\` 的 ID，以及 UTF-8 编码后长于 512 字节的 ID。

带有这类 ID 的实例无法导入，属于 9.x 的数据缺陷：在 V10 中没有任何命令能到达它。`check` 在它本来就要做的那一遍存储扫描中找出它们，用的是只针对聚合 ID 的模式，所以 MongoDB 为此读取 9.x 的 `(aggregateId, version)` 索引，只取回模式匹配的事件流；再由规则逐个判定。检查会按聚合各报一条 `PROBLEM`。问题给出实例数量，然后列出每个 ID 及其原因、事件流数量和租户，并写成 `excluded` 项用来命名它的 JSON 字符串，其中每个控制字符和普通空格以外的每个空白都会被转义：空 ID 写作 `"(empty)"`，含 `\u0000` 的写作 `"a\u0000b"`，以全角空格结尾的写作 `"o-1\u3000"`，便于复制，读回来仍是同一个 ID。工具在导入时不重命名任何 ID：要么在导入之前修正 9.x 存储中的 ID，要么连同原因排除这个实例。没有记录租户（或租户为空白）的事件流同样被 V10 拒绝，会以单独的 `PROBLEM` 按聚合 ID 列出。先确定每个实例的事件流是什么，再排除它，如示例中的 `{ "aggregate": "order-service.order", "stream": "(empty)", "reason": "…" }`。

V10 中 ID 即所有者的聚合（Manifest 中 `idSource = OWNER`）的实例还要检查所有者：它的事件流必须把它的 ID 记为所有者，与 V10 的记法一致。`check` 对每个这样的聚合读一遍所有者不是 ID 的事件流，由内核的规则逐条判定；每个聚合失败为一条 `PROBLEM`，按 `excluded` 的命名方式列出每个实例，并给出它的事件流记录的所有者、事件流数量和租户。在导入之前把 9.x 存储中每条事件流的 `ownerId` 设为它的聚合 ID，或者带着原因排除这个实例。为所有者固定的聚合（只属租户，或 ID 即所有者）写出 `wow.lifecycle.OwnerTransferred` 的映射同样让检查失败。

### 聚合 {#aggregates}

| 属性 | 含义 |
| --- | --- |
| `from` | 9.x 聚合，按它的流记录的 `contextName.aggregateName`。 |
| `to` | V10 聚合类型 `context.aggregate`。 |
| `commands` | `{from, to}`：流记录的每个 9.x 命令名（它的 `upstream_name` 请求头）及其 V10 命令。存储里出现的每个命令名都需要一项。 |
| `defaultCommand` | 没有记录命令名的流所对应的 V10 命令。不配置时，这样的流无法通过检查。 |
| `events` | 每个 9.x 事件；见下文。 |
| `state` | 9.x 快照的状态怎样读成 V10 的状态，只用于 `compare`：`fields` 重命名顶层字段，9.x 名字对应 V10 名字，每个 V10 名字只对应一个 9.x 字段（9.x 状态同时含有被重命名的字段和一个已叫 V10 名字的字段时，该字段即为差异，并列出两个 9.x 值）；`ignore` 在两侧都忽略某些字段，按 V10 名字，点分路径可以深入对象、穿过数组。只对按设计只存在于一侧的字段使用 `ignore`。 |
| `reservations` | 值中指明该聚合某个实例的每个 9.x `PrepareKey`；见下文。存储里的每个 `PrepareKey` 都需要一项。 |
| `tags` | 聚合的标签事件写过、或它的快照持有的每个 9.x 标签键，以及它变成的 V10 访问属性；见下文。存储里的每个键都需要一项，9.x 以后写入的键也一样：标签事件持有没有映射的键时，转换会让该流失败。 |
| `missingOwner` | 只能取 `"aggregate-id"`，也只用于在 V10 中 ID 即所有者的聚合（`idSource = OWNER`）：没有记所有者的事件流，导入时以实例的 ID 为所有者，与 V10 为每个这样的聚合所记的相同，并带上头 `wow.migrate.owner: aggregate-id` 表明这一点。记了别的所有者的事件流仍然让检查失败；不写这个键时，没有所有者的事件流也让检查失败。`draft-map` 从不写它：由人逐个聚合决定，先读检查的警告，它列出所有者只能由 ID 推定的每个实例（[检查映射文件](../migrate/data#_2-check-the-map)）。两个后果：**补上所有者等于给出一项 9.x 没给的访问**，9.x 不让这样的实例经用户的路由访问，所以 ID 若恰好是另一个真实用户的 ID，那个用户就得到这个实例，而工具发现不了：逐个核对警告列出的实例；**回退时补上的所有者会写回**：`export` 把它写进 9.x，此后 9.x 让那个用户能访问这个实例，与迁移前不同。 |

### 事件 {#events}

| 属性 | 含义 |
| --- | --- |
| `from` | 9.x 事件名。 |
| `fromRevision` | 这一项映射的 9.x 修订号；不写时匹配任意修订号。 |
| `to` | V10 事件名；对退役事件，是退役的名字。 |
| `toRevision` | 9.x 载荷在 V10 中对应的修订号，默认 1：9.x 的形状就是修订号 1，V10 的升级函数把它一路读到当前修订号。不能超过 Manifest 中的修订号。 |
| `fields` | 重命名载荷的顶层字段，9.x 名字对应 V10 名字。用于形状由 V10 固定的系统事件，例如 9.x 的 `OwnerTransferred.toOwnerId`；领域事件的变化应放在它的升级函数里。每个 V10 名字只由一个 9.x 字段重命名而来，否则映射文件被拒绝。互换（`a` 改为 `b`、`b` 改为 `a`）也算一一对应。载荷同时含有被重命名的字段和一个已叫 V10 名字的字段的流无法转换，并点出这两个字段：`check` 报告它，`import` 在导入某个聚合的第一条流之前也会报告它。直接映射为 `wow.lifecycle.OwnerTransferred` 或 `SpaceTransferred` 的事件，要写出它的 `ownerId` 或 `spaceId` 来自哪个 9.x 字段（载荷里本就叫这个名字时写 `"ownerId": "ownerId"`），否则映射文件被拒绝，因为 V10 读不了这个事件。 |
| `upgrade` | Skill 写的升级函数，记录下来供报告使用；工具不运行它。 |
| `retire` | 把记录按原样以 `to` 这个名字写入，V10 聚合把这个名字列为退役，所以加载时跳过它，流也保留它的版本。`to` 在 Manifest 中没有退役时，检查失败。只用于没有改变状态的事件：退役一个删除或状态变化会把它丢掉（[代码已删除的历史](../migrate/data#_2-check-the-map)）。 |
| `lifecycle` | `{to, fields}`：紧接着这个事件、在同一条流中写入的系统生命周期事件，用于实现了某个生命周期事件的 9.x 领域事件（`UserDeleted : AggregateDeleted`）。`to` 是 `wow.lifecycle.AggregateDeleted`、`AggregateRestored`、`OwnerTransferred` 或 `SpaceTransferred`；`fields` 从 9.x 载荷构造它的载荷，9.x 名字对应 V10 名字，后两者要给出 `ownerId` 或 `spaceId`。9.x 的 `ResourceTagsApplied` 没有对应的生命周期事件：用 `tags` 映射它。不能与 `drop` 或 `retire` 一起用。 |
| `drop` | 把这个事件从它的流中去掉。检查对每个这样的事件类型告警，并写明它有多少个事件。如果一条流的事件全被丢弃，这个版本就是空的，检查会拒绝：这样的事件要用 `retire` 映射。 |
| `tags` | 用于 9.x 的标签事件（`default_resource_tags_applied`，或实现了 `ResourceTagsApplied` 的领域事件）：它的 `tags` 变成 V10 事件 `to` 的字段，每个映射为 `APPLIED` 的键一个，以它的访问属性命名，每个值按该属性的 Manifest 条目转换。每个这样的字段都会写入，缺失的键写作 `null` 或 `[]`，就像 9.x 替换整个标签映射那样；载荷的其他字段保留，并按 `fields` 重命名。这些字段只属于标签：`fields` 把某个字段重命名为其中之一时，映射会被拒绝；载荷里有同名字段的流无法转换，因为一个值会覆盖另一个；`check` 会报告它，`import` 在导入某个聚合的第一条流之前也会报告它。不能与 `drop` 或 `retire` 一起用。 |

### 标签 {#tags}

9.x 以两种方式给聚合打标签：它的标签命令（`default_apply_resource_tags`）设置标签，其事件（`default_resource_tags_applied`）替换整个标签映射；实现了 `StateAggregateTagsExtractor` 的状态在每次提交时推出标签，9.x 保留它返回的结果：合并已有标签的提取器（9.x 示例中的就是这样）会保留自上一个标签事件以来打上或推出过的每一个值。V10 没有标签：每个键变成状态的一个访问属性（`@Access`），即某个领域事件设置的字段，或者状态的一个函数（[标签与基于属性的访问](../migrate/source#tags-and-attribute-based-access)、[声明访问属性](../guide/ownership#declare-access-attributes)）。

| 属性 | 含义 |
| --- | --- |
| `key` | 9.x 标签键。 |
| `to` | V10 访问属性，按聚合的 Manifest 声明它的名字。不写时，这个键不迁移。 |
| `source` | 它的值从哪里来。`APPLIED`（默认）：标签事件设置它，映射的标签事件写入状态字段。`DERIVED`：9.x 的状态推出它，V10 用一个 `@Access` 函数推出它。`BOTH`：既被设置又被推出，像在 9.x 中那样由提取器说了算，所以由 V10 推出它，标签事件略去它设置的值。 |
| `reason` | 没有 `to` 时必填：为什么不迁移这个键。略去一个键会改变谁能读取数据，所以映射文件记下原因，检查把它作为警告打印出来。 |

值按属性的 Manifest 条目转换：多值属性持有这个键去重后的值，单值属性持有它唯一的值或 `null`；`STRING` 属性的每个值在 PostgreSQL 和 MongoDB 目标上都不超过 2,048 UTF-8 字节；`INTEGER` 属性把每个值读作整数，即带或不带符号的 ASCII 数字、在 64 位整数范围之内（前导零不计），`BOOLEAN` 属性读取 `true` 或 `false`，不区分大小写。检查和它在存储里的计数按同一规则读取值。

以下情况检查失败：

- 标签事件写过、或快照持有的某个键没有映射，或者映射指向 V10 聚合没有声明的属性；
- 某个键由标签事件写过、却映射为 `DERIVED`，或者只有快照持有、却映射为 `APPLIED`；
- 标签事件为某个 `APPLIED` 键写入了它的属性容纳不了的值：单值属性有两个或更多的值、`STRING` 属性有超过 2,048 UTF-8 字节的值，或者整数、布尔属性的值不是整数或布尔值。问题给出它们的计数，并列出至多三条持有它们的流；
- 标签事件的映射没有 `"tags": true`，或者它写入了已映射的键、却被丢弃。

检查与转换一样，按名字和修订号读取每个事件的映射项。

转换按同样的规则检查每条流，因为存储在检查之后可能已经变化，而 `tail` 只对照 Manifest 检查映射的目标：持有标签的事件在聚合写入属性时被丢弃，以 `"tags": true` 映射的事件或被丢弃的事件持有没有映射或映射为 `DERIVED` 的键（转换只写入映射为 `APPLIED` 的键，被丢弃的事件一个也不写），或者 9.x 的标签事件的映射没有 `"tags": true`，这样的流会失败，并写明流和事件。其他事件把它的 `tags` 对象原样作为载荷的一个字段保留。

它对以下情况发出警告：不迁移的键，并引述它的原因；映射为 `BOTH` 的键；存储里没有的已映射键；载荷含有 `tags` 对象的其他事件；以及快照持有推出键的属性容纳不了的值，并列出至多三个实例。导入不写入这些值。对于多值或无法读作整数、布尔的值，`compare` 会报告它们：9.x 把它的状态推出的值并入它保存的标签，所以快照里可能在一个键的当前值旁边还留着它以前的值。对于超过 2,048 UTF-8 字节的 `STRING` 值，只要 V10 推出的文本相同，`compare` 不会报差异，但 V10 会拒绝写入该快照，也会拒绝推出该值的提交。

`compare` 把键映射到的每个属性记作 `$access.<attribute>` 比较：9.x 快照的标签按导入的方式转换（但 `compare` 接受任意长度的文本），与 V10 从重建的状态推出的属性比较，两侧以同样的方式规范化，所以多值属性的值的顺序从不构成差异。状态比较把这个属性从状态中略去。状态字段与它的属性不同名时（`@Access("org") val orgPath`），把这个字段列进 `state.ignore`。

```text
DIFFERS example-service.order (0)/0VY3GwaK4OmV00E v6: $access.region: 9.x "west", V10 "east"
```

### 预留 {#reservations}

9.x 把每个 `PrepareKey` 存在集合 `prepare_<name>` 里，每个键一个文档。永久准备的键变成已确认的预留；有存活时间的键或已过期的键被跳过。

| 属性 | 含义 |
| --- | --- |
| `from` | 9.x `PrepareKey` 的名字。 |
| `namespace` | 决定函数预留这个键所用的 V10 命名空间。 |
| `tenancy` | `TENANT`（默认：在所有者的租户内唯一）或 `SYSTEM`（跨租户唯一，9.x 的每个键都是这样）。必须与 V10 代码预留时用的租户范围一致。 |
| `ownerId` | 所有者 ID 在 9.x 值中的点分路径；不写时，值本身就是 ID。所有者的租户是它的 9.x 流所记录的租户。 |

所有者没有 9.x 流、或者其 ID 出现在多个租户的流里的键，标为 `UNRESOLVED`。空的或不是合法文本的键也是，因为没有聚合能预留它；目标是 PostgreSQL 时，含 `\u0000` 的键也是：导入会记下每个键的原文，而放在目标里的检查点存不下它。在 V10 中已被另一个所有者持有、且不是这个工具预留的键，会让导入停下。

### 订阅 {#subscriptions}

V10 订阅的名字是 `<processor>.<function>`。

| 属性 | 含义 |
| --- | --- |
| `from` | 9.x 处理器，按 9.x 执行记录的 `contextName.processorName`。 |
| `to` | V10 处理器名；默认与 9.x 的相同。 |
| `functions` | 重命名 9.x 函数：不带点的值是 V10 函数名；带点的是完整的订阅名，用于移到了另一个处理器的函数。 |

以下情况检查失败：映射文件所迁移的某个上下文里有未解决执行的处理器没有映射、某个处理器被映射了两次，或者得到的订阅不在 Manifest 中。

每个未解决的执行变成一个停放的条目：

| 停放的条目 | 来自 9.x 执行的 |
| --- | --- |
| 订阅 | 它的函数的映射 |
| 聚合 | 它的聚合所映射的 V10 类型，以及它的 ID 和租户 |
| 起始版本 | 它的事件的版本 |
| 原因 | `<errorCode>: [9.x execution <id>]`：说明什么失败了，从不包含 9.x 的消息或堆栈，因为它们可能带有失败所涉及的值；它们留在标记所指明的 9.x 执行中 |
| 失败时间 | 它最后一次尝试 |
| 重试次数、重试时间 | 它的重试次数，以及最后一次重试的时间 |
| 重试规格 | 它的重试规格 |
| 可恢复 | 它的可恢复标记 |

处理器没有映射、聚合不在映射文件的导入范围内、订阅读的是另一个上下文发布的事件流，或者 V10 日志里没有它的版本，这样的执行标为 `UNRESOLVED`；目标是 PostgreSQL 时，错误码、聚合 ID 或租户含 `\u0000` 的执行也是。同一订阅和聚合的两个执行合并为一个条目，从较早的版本开始。

切换之前 9.x 会继续重试执行。从第一个执行开始的遍历（`import --final`、`import --restart`）把导入为某个执行停放的条目更新为 9.x 现在持有的样子：上表中的原因、失败时间和重试状态，前提是 V10 在读到这个条目之后没有再写过它。一旦 V10 已经启用，或者操作员已经在目标的失败台账中修改过条目（可恢复标记、重试策略、重试/跳过请求，或 V10 已调度、重试、停放过条目），`import` 默认拒绝覆盖这些标记；需要显式覆写已导入的补偿条目时传入 `--overwrite-compensation`。V10 自己停放或再次停放的条目从不改动，另一个较早的执行停放的条目也不改动。`compare` 把落后于其执行的导入条目报告为 `DIFFERS`。

### 起草映射文件 {#draft-the-map}

映射文件的大部分内容，是把 9.x 的 `snake_case` 名字改成 V10 的类名。`draft-map` 根据 9.x 存储里有的名字和 V10 的 Manifest 写出这些条目，写到配置里指定的映射文件，或者 `--out` 指定的文件。没有 `--force` 时，它从不替换已有的文件；`--dry-run` 只打印草稿。

它按确定程度从高到低匹配名字：

1. **9.x 的生命周期。** `default_aggregate_deleted`、`default_aggregate_recovered` 和 `owner_transferred` 变成 `wow.lifecycle.AggregateDeleted`、`AggregateRestored` 和 `OwnerTransferred`，最后一个只用于有所有者的聚合。`default_delete_aggregate` 和 `default_recover_aggregate` 变成 V10 聚合启用的生命周期命令。9.x 的标签事件 `default_resource_tags_applied` 以 `"tags": true` 变成 V10 聚合里名字含有 tag 一词的那个唯一事件（`OrderTagged`、`TagsAssigned`），标签命令 `default_apply_resource_tags` 变成名字含有这个词的那条唯一命令（`TagOrder`）；没有这样的事件或命令时，草稿写上 `<Aggregate>Tagged` 和 `Tag<Aggregate>`，并标为 `REVIEW`。它按每个键的来源起草 `tags`：标签事件写过的键为 `APPLIED`，只有快照持有的键为 `DERIVED`，各自映射到单词相同的访问属性，或者标为 `UNMATCHED`。
2. **完全一致。** 9.x 名字就是 V10 名字、它的某个曾用名、它的完整名字（`example.order.OrderCreated`），或者它的类的限定名。
3. **按单词。** 比较 9.x 名字的最后一段和 V10 名字时忽略大小写、`_`、`-` 和点，所以 `order_created` 和 `order-created` 都匹配 `OrderCreated`。

每一步里，只有一个候选就是匹配，有多个就是有歧义；一个都没有，就进入下一步。匹配到 V10 聚合已退役事件的 9.x 名字，以 `retire` 映射。挂载的命令从不算匹配，因为流里记录的是它被转换成的命令。

9.x 上下文匹配同名的 V10 上下文，或者去掉 `service` 后缀后同名的上下文（`order-service` 就是 `order`），或者 Manifest 里唯一的上下文。9.x 聚合匹配该上下文里同名的 V10 聚合。没有同名的，就匹配事件覆盖了它至少一半事件的那个聚合，前提是只有一个聚合覆盖得最多。

匹配不上的，它都不写进映射，所以在有人补上映射之前，检查会拒绝这份草稿。它把每一处列进草稿的 `exceptions` 并打印出来：

| 标记 | 由人做什么 |
| --- | --- |
| `UNMATCHED` | 为它列出的 9.x 聚合、事件、命令、`PrepareKey` 或标签键写映射。没有任何 V10 名字匹配它。 |
| `AMBIGUOUS` | 在同样匹配的几个 V10 名字中选一个。 |
| `UNSOURCED` | 确认这个 V10 聚合、事件或命令没有 9.x 来源。通常它是 V10 新增的。 |
| `RENAMED` | 确认这个 9.x 聚合变成了它的事件所匹配的那个 V10 聚合。 |
| `REVIEW` | 存储里某个事件有多个修订号、而它们形状不同时，用 `fromRevision` 拆开映射；为没有记录命令的流设置 `defaultCommand`；或者确认映射到 Manifest 唯一上下文的 9.x 上下文。 |

它不写 `headers`、`state`、预留或订阅的映射：这些需要人来写。每一行都解决之后删掉 `exceptions`；在那之前，检查会把每一行作为警告打印出来。

## 导出 {#export}

`export` 反向读取映射文件。每条 V10 流都换回它的 9.x 聚合、事件名和修订号、字段名以及保留的请求头，打标签事件换回它的 `tags`：它设置的每个属性放回它的 9.x 键下，值写成字符串，没有值的属性不写这个键；根命令的 ID、命令 ID、命令的 9.x 名字和操作人的 ID，变成 9.x 的 `trace_id`、`upstream_id`、`upstream_name` 和 `command_operator` 请求头。一条流的 9.x ID 由它的引用和版本推出，每次运行都相同。不带 `fromRevision` 映射的事件，换回 9.x 存储中它这个名字的最新修订号，修订号按版本比较（`0.0.10` 在 `0.0.9` 之后），存储中没有时换回 9.x 的默认值 `0.0.1`；两个映射到达同一个 V10 事件时，由 `fromRevision` 较新的那个给出它的 9.x 修订号和字段名。每个事件得到 9.x 为它的名字和修订号记录的事件体类型，小数写成 `Decimal128`（`Decimal128` 无法精确表示的小数按 `REFUSED` 拒绝）。

`<context>.schedule`（Wow 为 `@OnSchedule` 任务内置的聚合）的流不持有 9.x 的事实，留在 V10 中：扫描会注明它们留在 V10，`export` 跳过它们且不计入计数。紧接在以 `lifecycle` 组合了它的事件之后的生命周期事件，当其载荷恰好是 `lifecycle.fields` 从该事件构造出的内容时会被略去；其他未映射的生命周期事件仍然拒绝。

它写入 `source` 所指的 9.x 存储，而且只写入带有 9.x 唯一索引 `(aggregateId, version)` 的集合，这个索引由 9.x 启动时创建；没有它，`export` 会停下，并打印创建它的命令。它的检查点是每个 V10 上下文和分区已写入的最后一个日志位置。

## 检查点 {#checkpoints}

检查点（格式 1）保存每一轮进行到哪里：

- 按 9.x 聚合：导入、追尾及其最后一轮结束的时间、比对、快照写入，以及 `compare` 确认 9.x 提交的每一条流都在日志里的位置；比对和快照写入还记录各自开始时 V10 日志的末尾，比对还记录它的指纹、存在差异的实例和 V10 状态重建不出来的实例（各最多 1000 个），快照写入还记录写不出快照的实例（最多 1000 个），`compare` 和 `snapshot` 从那里继续；中途停下的再次比对还记录开始的位置、最后比对的实例和到目前为止发现的结果；
- 按 `PrepareKey`：预留导入；
- 补偿导入；
- 按 V10 上下文和分区：导出。

导入还会在预留每个键之前先记下它，这样之后的导入可以释放 9.x 已放弃的键。它记的是 9.x 键的原文，因为还要拿它去问 9.x，而 V10 只保存摘要。只有这些记录、检查点（存着遍历到的最后一个键）和工具的输出（会提到键）里还留有原文：[切换最终确认后把它们删掉](../migrate/cutover#delete-the-9-x-keys)。停下的运行最多重复它当时在处理的几页：正在追加的两页，以及预先读取的一页。

**保存在文件里**，这是默认方式。检查点文件旁边是 `<checkpoint>.reservations.jsonl`，即预留的键。把这两个文件放在一起。每次改动都持有 `<checkpoint>.lock` 上的锁，并原子地替换文件。两个文件在运行依赖其记录之前都已落盘，包括它们在目录中的名字：即使断电，键也在预留之前就已记下。落盘失败时，运行失败。

**保存在目标里**，即 `"checkpoint": "target:<name>"`。在另一台机器上的运行，或重启后的 Pod，都能在日志旁边找到它们：

- 每个名字的检查点是 `wow_migrate_checkpoint` 里的一行（PostgreSQL 的表，或同名的 MongoDB 集合），内容与文件相同；
- 预留的键是 `wow_migrate_imported_key` 里的行；
- 每次改动都是对所存版本的比较并交换，冲突时重试。

这两张表都以格式 1 记录在 `wow_format` 里，与各存储的表一样。每次写检查点的运行都会打开它们，检查点保存在文件中时也是如此，因为目标的标识记录在那里。在 PostgreSQL 上，工具总是会创建它们（PostgreSQL 目标拒绝设置 `target.ddl`）；在 MongoDB 上，它们与各存储的集合一样遵循 `target.ddl`。已存在却没有格式记录的同名表或集合会被拒绝，与存储拒绝这类表的方式相同：删掉它，迁移会从它的 9.x 源头重新开始。

**严格读取。** 本版本工具不认识的段、属性或行会使运行被拒绝，并指出它：那是更新的版本写的，请用那个版本继续。工具绝不会在去掉它不认识的内容之后改写更新版本写下的东西。检查点写明自己的格式 `"format": 1`，没有写明的检查点会被拒绝，在文件里和在目标里都是如此。预留键文件以格式标记 `{"format":1}` 开头，没有该标记的文件会被拒绝。

### 检查点所针对的存储 {#the-stores-they-were-made-against}

检查点记录它们所针对的 9.x 源和 V10 目标（`"stores": {"source": …, "target": …}`），因此运行绝不会从另一个存储的进度继续：否则，针对预发目标完成的导入会向生产环境什么也不导入，却报告 `Import done.`。

- **源**是检查点所依据的每个集合的 MongoDB UUID，按集合名记录：映射文件所写每个聚合的 `<aggregate>_event_stream` 集合，配置写明补偿时还有补偿执行记录的集合（`execution_failed_snapshot`）。MongoDB 在创建集合时赋予它 UUID，所以同一数据库换一个主机名或地址仍是同一个源，而未使用 `--preserveUUID` 恢复的副本是另一个源。已记录的集合 UUID 变了（删除后重建）或已不存在，源就是另一个。检查点尚未记录的集合则继续运行并被记录：已映射聚合的第一条流、新增的补偿配置、映射文件新增的聚合。从映射文件移出的聚合保留其记录，移出期间不检查。映射文件没有写的集合不会读取。没有 UUID 的集合（MongoDB 3.6 之前）会使运行被拒绝，并指出该集合：工具读不出的标识无法区分两个存储。
- **目标**是首次运行记录在目标的检查点表 `wow_migrate_checkpoint` 中的随机 ID，作为名为 `@target` 的独立一行（或一个文档），这是检查点不可能取的名字；之后的每次运行都读回它，从不改写。无论检查点保存在文件中还是目标中都会记录它，从备份恢复的目标会保留它。

存储与检查点所写不同的运行会被拒绝，不写入任何检查点，并指出哪一方不同，源不同时指出哪些集合（在此之前它可能已创建工具的表并记录了目标的标识）。用 `--restart` 运行该命令（`tail` 则用 `import --restart`），可针对本次运行的存储重新开始检查点，或者指定一个新的检查点。针对其他存储的重新开始会丢弃所有条目，包括其他命令的；目标不同时，还会忘掉检查点旁记录的、在另一个目标中确认的预留键；只有源不同时则保留它们，因为从头遍历会让它们与新的源一致。运行期间发现检查点已针对其他存储重新开始的运行，会在下一次读取时停止。比对的指纹包含两个标识，因此针对一对存储记录的比对结果绝不会代表另一对；此后新记录的集合（已映射聚合的第一个集合或新增的补偿）也会让比对重新开始。

任何保留了集合 UUID 和 `@target` 记录的副本，例如任一存储的文件系统快照，对检查点来说都是同一个存储：请为每个环境使用各自的检查点。

较早版本写下的检查点没有写明存储：首次运行把它们当作针对自己的存储所做，打印一条 `WARNING`，并记录下来。若目标的检查点集合不存在且工具不得创建它（`target.ddl` 为 `validate` 或 `none`，检查点保存在文件中），这样的继续运行会不经检查地进行，打印一条写明该集合的 `WARNING`，在它存在之前不记录任何内容；在那里的新运行会被拒绝，并写明该集合。此后较早版本的工具会拒绝这些检查点，因为它严格读取。

### 每类运行同时只有一个 {#one-run-of-each-kind-at-a-time}

写检查点的运行在结束之前一直持有其命令的角色：

| 角色 | 命令 |
| --- | --- |
| `import` | `import`、`import --final`、`tail`、`export` |
| `compare` | `compare` |
| `snapshot` | `snapshot`、`import --snapshots` |
| `export` | `export` |

`export` 同时持有 `import` 角色，因为它写入导入和追尾所读的 9.x 存储。不同角色的运行共用检查点，各写各的条目，例如 `tail` 与 `compare` 并行。`check`、`draft-map` 和演练运行（dry run）不持有角色。

- **检查点文件。** 每个角色是 `<checkpoint>.<role>.lock` 上的一把操作系统锁，进程无论怎样结束，系统都会释放它。发现锁被持有的运行立即失败，并给出锁文件记下的那次运行。
- **保存在目标里的检查点。** 每个角色是目标自己的租约存储里的一份租约（`wow_lease`，服务为 `''`、组为 `wow.migrate.checkpoint/<name>`，即工具自己的组）：30 秒，每 10 秒续约一次。没有释放租约就停下的运行不再续约，它的租约就会过期。发现角色被持有的运行最多等一个租约期，等它结束后接手。持有者一直续约时，这次运行失败并给出持有者：

  ```text
  FAILED The checkpoint target:order-service is in use: tail on migrate-data-tail-5c7d9 (pid 1, run 019a…) holds its import lease, renewed while it runs (now until 2026-11-03T10:15:30Z). One import, import --final, tail or export runs on a checkpoint at a time: stop that run, or wait for it to end.
  ```

  每次写入都带着这次运行各租约的 epoch。设想一次运行暂停的时间超过了租约期，另一次运行接手租约并写入。前一次运行的下一次写入就会失败，即使它还不知道自己已经失去租约，然后它不写任何东西就停下：

  ```text
  FAILED This run lost its import lease of the checkpoint target:order-service to another run, which has written the checkpoint since (lease epoch 2, this run's 1). It stops without writing.
  ```

切换点保存在 V10 目标里、日志旁边：每个分区一行检查点，不属于任何服务（`service` 为 `''`，没有节点会用它），组为 `wow.migrate/<context>`，不带代，名为 `cutover`，每一轮只会把它往前移，从不后退。服务的订阅把它及之前的条目视为导入的，它的传输 Sink 也把它们标为导入的发布出去（[从 9.x 导入的历史](../guide/published-streams#history-imported-from-9x)）。演练运行（dry run）不记录切换点。

