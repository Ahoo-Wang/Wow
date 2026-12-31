---
title: 迁移数据
description: 使用 `migrate-data` 分步迁移 9.x 事件历史、预留键与未解决补偿执行：配置、校验映射、导入、比对状态、生成快照、盖章访问属性与回滚。
outline: deep
---

# 迁移数据

`migrate-data` 负责把 9.x MongoDB 中的事件历史、已确认的 `PrepareKey` 预留键以及未解决的补偿执行导入 V10，并逐一核验 V10 重建的状态与 9.x 快照一致。所有命令行参数与配置字段见 [migrate-data 参考](../reference/migrate-data)；服务群依赖梳理、演练验收与切换编排见[切换](./cutover)。

工具支持两种执行模式：

| | 离线模式*（默认推荐）* | 在线模式*（超大历史库）* |
| --- | --- | --- |
| 9.x 停写时机 | `import` 之前，覆盖整个迁移过程 | 仅在 `import --final` 阶段停写；历史在 9.x 照常服务时导入 |
| 工具步骤 | `check` → `import` → `compare` → `snapshot` | `check` → `import` → `tail` → 双跑 `compare`/`snapshot` → `import --final` → `compare`/`snapshot` |
| 适用场景 | 全量导入耗时能放进可接受的停写窗口 | 全量导入超过停写窗口（[离线还是在线](./cutover#offline-or-online)） |

## 搬什么，不搬什么 {#what-moves-and-what-does-not}

| 9.x 数据 | V10 结果 |
| --- | --- |
| MongoDB 事件存储中的事件流 | V10 事件日志条目（PostgreSQL 或 MongoDB） |
| 快照 | 不直接复制：用于与 V10 重建状态比对，再由 V10 生成新快照 |
| 已确认的 `PrepareKey` 键 | 已确认的预留键 |
| 补偿服务未解决的执行 | V10 服务失败台账中停放的聚合 |
| 自定义投影及读视图 | 不迁移：由 V10 订阅从日志自动重建 |
| 打上与推导的标签 | V10 `@Access` 访问属性：打上的写入对应领域事件，推导的由 V10 重算 |

每条导入的流完整保留版本号、命令 ID、请求 ID 与提交时间，延续幂等语义与历史时间线。缺少请求 ID 的流改用命令 ID；若请求 ID 与同类型同租户的其他流冲突，则改写为 `<请求 ID>#<9.x 流 ID>`；该 ID 也被占用时，取 `<请求 ID>#<9.x 流 ID>#2`、`#3` 等后续编号中第一个未被占用的，在同一份日志上重跑时每条流仍沿用已有的 ID。租户与聚合 ID 组成 V10 聚合引用，所有者与空间遵循 V10 归属模型，操作人取自 9.x 操作人请求头，9.x trace ID 转为因果根。未在映射中声明的自定义请求头、9.x 框架头与等待头会被丢弃。

## 开始之前 {#before-you-start}

- **已改写的 V10 源码。** V10 服务编译通过、领域测试全绿，并已产出各服务的合并 Manifest。
- **完整的 `migration-map.json`。** 由 `wow-migrate` 在改写源码时产出（[映射文件](../reference/migrate-data#the-map)）。大型服务可先用 `draft-map` 基于 9.x 存储与 Manifest 生成初稿并列出待确认项（[起草映射文件](../reference/migrate-data#draft-the-map)）。
- **9.x MongoDB 读权限。** `migrate-data` 默认只读 9.x 库，仅在创建 `tail` 提交时间索引（`source.createCommitTimeIndex`）或回滚执行 `export` 时写入。
- **空的 V10 目标库**（或仅被本工具写过的目标库）。早期 10.0.0 预发布版写下的目标不向后承接，请导入全新空库（[从 10.0.0 预发布版升级](../operate/upgrades#from-a-10-0-0-pre-release)）。
- **在 `classpath` 挂载 V10 领域包。** `compare` 与 `snapshot` 会执行服务真实的 V10 演化函数与 `@Upgrade`。
- **确定每个上下文的分区数**，且必须与 V10 节点 `wow.log.partitions` 一致。

生产切换前务必在生产规模副本上完整演练一遍（[演练必须留下什么](./cutover#what-the-rehearsal-must-leave)）。

## 1. 配置 {#_1-configure}

在 `migration-map.json` 旁创建配置文件；相对路径按该文件所在目录解析，`env:NAME` 从环境变量读取密钥：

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

在目标 Wow 版本的源码检出目录运行：

```bash
./gradlew :migrate-data:run --args="check --config /path/to/migrate-data.json"
```

或直接运行官方镜像 `ahoowang/wow-migrate-data:<version>`（[运行](../reference/migrate-data#running)）：

```bash
docker run --rm -v /path/to/migration:/config:ro -e WOW_PG_PASSWORD \
  ahoowang/wow-migrate-data:<version> check --config /config/migrate-data.json
```

### 在存储同集群内运行 {#run-it-next-to-the-stores}

导入按流推进，网络往返延迟会直接决定总耗时。若存储部署在 Kubernetes 中，请直接使用 [`deploy/migrate-data`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/migrate-data) 在集群内运行（批处理命令用 Job，`tail` 用单副本 Deployment），避免长时间走 VPN 或 `kubectl port-forward`：

- **服务类文件：** 由 init 容器把 V10 服务镜像中的 `/service/lib` 复制到共享卷（`"classpath": ["/service/lib"]`）；无需填写 `manifests`，工具像节点启动一样直接合并 jar 中的 Manifest 片段。
- **配置与密钥：** 配置文件与映射文件挂载 ConfigMap，密码通过 Secret 注入（`env:NAME`）。
- **目标库检查点：** 设置 `"checkpoint": "target:<name>"`，确保 Pod 重建后精准续跑，并靠独占租约防止同类任务并发写入（[检查点](../reference/migrate-data#checkpoints)）。检查点会绑定具体的 9.x 源库与 V10 目标库（[检查点所针对的存储](../reference/migrate-data#the-stores-they-were-made-against)）：每次新运行（含文件检查点）都会在 `wow_migrate_checkpoint` 中记录目标标识，因此在 `target.ddl: validate` 下需先建 `wow_migrate_checkpoint` 与 `wow_migrate_imported_key`（含索引），`none` 下需先建 `wow_migrate_checkpoint`（续跑旧版检查点在表缺失前会告警继续）。旧版工具会拒绝新版写出的检查点，请用同一版本完成整次迁移。
- **网络策略：** 禁止全部入站，仅放行至 DNS、9.x MongoDB 与 V10 目标库的出站流量。

Job 重试策略可依据退出码：校验失败、参数错误与比对差异会立即退出；OOM（`3`）或存储/网络超时（`5`）可安全重跑并从检查点续接。

在演练 kind 集群中，50,000 个订单全量导入在集群内耗时 99 秒，经 NodePort 为 114 秒，经 `kubectl port-forward` 为 227 秒（测于首次导入新增预扫描之前，见[2. 检查映射文件](#_2-check-the-map)；请在你的演练中实测两项耗时）。

## 2. 检查映射文件 {#_2-check-the-map}

`check` 会对照 `migration-map.json` 与 V10 Manifest 扫描 9.x 存储且不写任何数据。逐项修复所有 `PROBLEM` 直至通过，必要时再运行 `import --dry-run` 验证全量转换链路但不落库。

### 校验失败项与修复方式 {#validation-failures-and-how-to-fix-them}

| 失败类别 | `check` 检查出的问题 | 修复方法 |
| --- | --- | --- |
| **未映射类型或目标与 Manifest 不符** | 9.x 存量事件类型、修订号、命令、`PrepareKey` 或补偿处理器未映射；映射指向的 V10 名称不在 Manifest 中或修订号过高；退役事件未列在 Manifest `retiredEvents`；丢弃事件会导致某版本变空（不致版本变空的被丢弃事件类型按类型报警告并附事件计数） | 补全映射条目、对齐 Manifest 修订号与退役列表；会导致空版本的事件改为标记 `retire` 而非丢弃 |
| **`PrepareKey` 的 `ttlAt` 非日期** | 已映射 `PrepareKey` 的 `ttlAt` 不是日期类型（如手工改成了数字）；输出总数及前 20 条与各自类型 | 在 9.x 库中改回真实过期 `Date`；永久键设为 `new Date(148204944000000)` |
| **缺少 `(aggregateId, version)` 索引** | 事件流集合缺少 `(aggregateId, version)` 索引（带 `partialFilterExpression`、自定义 collation 或隐藏索引均不计入） | 在 9.x 执行打印出的 `createIndex` 命令；若不存在跨租户重名 ID 或重复版本，加上 `unique: true`（9.x 启动、`export` 均要求唯一索引，也可避免 `check` 在 9.x 侧占用额外临时磁盘做归并） |
| **非法聚合 ID** | 空、空白、`(none)`、超 256 字符、含控制字符（含 `\u0000`）、首尾空白、`.`、`..`、含 `/` / `;` / `\` 或 UTF-8 超 512 字节（[聚合 ID](../reference/http#aggregate-ids)）；按转义格式列出 ID、流数量与租户 | 导入前在 9.x 同步修正事件流、快照及外部引用中的 ID，或在映射中写入 `excluded` 并附 `reason`（[映射文件](../reference/migrate-data#top-level)） |
| **非文本 ID 或跨聚合混放事件流** | `aggregateId` 非文本（无法通过 `excluded` 排除）；`contextName`/`aggregateName` 缺失或非文本（立即中止检查）；待读集合中混入其他聚合的事件流（未读备份集合仅报警告） | 在 9.x 库中修正 ID，或将错放的事件流移回对应集合/删除 |
| **版本号断裂或重复** | 缺少版本 1、中间断号、非整数版本或无唯一索引导致的重复版本；打印断点流 ID 与版本号。（丢失末尾几条流能通过 `check`，会在 `compare` 暴露） | 在 9.x 修复历史（补齐断号、改版本号、删重复条）或排除该实例并说明原因（若 `check` 后库又变动，`import` 同样会拒绝） |
| **`idSource = OWNER` 所有者不符** | `OwnerPolicy.AGGREGATE_ID` 聚合的事件流记录了其他所有者或无所有者（导入后 V10 会答复 `404 wow.aggregate.not-found`） | 导入前在 9.x 将每条流的 `ownerId` 改为聚合 ID、排除该实例，或仅针对**无所有者**流评估下方 `missingOwner` |
| **固定租户不匹配** | 固定租户聚合（`wow.aggregates.[<ctx>.<agg>].tenant` / `@StaticTenantId`）存在落在其他租户的实例；未固定租户的类型若全部实例都在同一个非 `(0)` 租户则报警告 | 在 `migrate-data.json` 的 `tenants` 同步配置（见下）；将宿主与 `tenants` 对齐到实际租户，或排除离群实例 |
| **非法 `OwnerTransferred`** | 为固定所有者聚合（`TENANT` 或 `idSource = OWNER`）映射了 `wow.lifecycle.OwnerTransferred`（`to` 或 `lifecycle`） | 去掉该事件的所有者转移映射，或直接丢弃 |
| **事件流转换失败** | 全量转换扫描发现：缺 `commandId` 或无事件；载荷同时含旧字段与 V10 重命名字段，或缺生命周期字段；租户/所有者/空间/请求 ID/事件名/修订号非文本，或头为对象/数组；MongoDB 目标或标签事件载荷非 JSON 对象；PostgreSQL 目标文本/载荷含 `\u0000` | 修正 9.x 事件流（及对应快照）或排除该实例。遇到缺失/非文本错误时 `check` 会跳过该实例剩余流，修完后需重跑。注意：首次 `import` 前也会对每个聚合跑一遍此扫描，需计入停写预算 |
| **坏预留键或补偿条目** | 预留键或未解决执行缺少必要字段、或重试状态非法（如负重试次数）直接报错。`import` 会略过的每个键或执行均在 `check` 中按原因报警告但不致失败：无单一有效所有者的永久键（缺 `ownerId`、无主、跨多租户、空或畸形）、被映射排除的键/执行、TTL 尚未到期的键（已过期不列）、目标 V10 订阅无法停放的执行、失败时所在版本在 9.x 库中已不存在的执行，以及写入 PostgreSQL 时含 `\u0000` 的键/执行或超 2,600 字节（UTF-8）索引行的执行（`import` 逐条输出 `UNRESOLVED`，带 TTL 的键仅计数） | 在 9.x 或映射中修正损坏记录与 `ownerId`；让带 TTL 的键在 9.x 确认或释放；切换前在 9.x 处理完含 `\u0000` 或超长的执行（重试或跳过）并重新预留键 |
| **所有者或空间超 2,048 字节（任何目标库）** | 事件流的 `ownerId` 或 `spaceId`，按 V10 将记录的值计（含所有者或空间转移事件设置的），超 2,048 UTF-8 字节。PostgreSQL 与 MongoDB 上 V10 都不接受更长的值：会拒绝该实例的快照和它的下一条命令。逐个打印字段名与长度，不打印值 | 缩短或修正 9.x 事件流与快照，或写明 `reason` 排除该实例 |
| **PostgreSQL 索引行超限（>2,704 B）** | `tenant` 与（`aggregateId`、`requestId`+流 ID / `commandId`、`owner`、`space`）任一项之和超 2,600 UTF-8 字节（即便 PG 可压缩也拒绝；`PrepareKey` 存摘要不受限） | 缩短或修正 9.x 事件流与快照，或写明 `reason` 排除该实例 |

### 特殊映射规则与选项 {#special-map-rules-and-options}

- **在 `migrate-data.json` 镜像固定租户。** `check` 不读取服务配置，请把宿主的固定租户抄到 `tenants`（[配置文件](../reference/migrate-data#configuration-file)）：

<!-- sample: fragment -->

```json
"tenants": { "example.region": "platform" }
```

- **补填缺失所有者（`"missingOwner": "aggregate-id"`）。** 针对 `idSource = OWNER` 聚合，启用该项会把**无所有者**的流补填为实例 ID（附头 `wow.migrate.owner`），检查改为输出警告并列出所有推定实例（已记其他所有者的流仍失败）。启用前务必评估两个后果：
  1. *新增访问权限：* 9.x 曾拒绝用户路径访问这类无所有者实例；若实例 ID 恰与另一真实用户 ID 撞号（如共用序列），该用户会获得访问权，务必逐条核查警告列表。
  2. *回滚写回：* `export` 会把补填的所有者写回 9.x，回滚后该用户仍可访问。
- **全量解码校验（`check --decode`）。** V10 使用 Jackson 3 Kotlin 模块，拒绝非空集合中的 `null` 元素（如含 `null` 的 `List<String>`）。运行 `check --decode` 用 V10 模型一次扫完所有 9.x 事件。切勿为旧数据放宽领域模型类型：请从 `toRevision`（9.x 形状为 `1`）编写 `@Upgrade` 清洗 `null` 元素、补全缺失默认值或转换旧 Wow 查询类型（[事件与状态](./source#events-and-state)），并将 `@Revision` 提升到其上，重跑直至零错误。
- **V10 不读取的字段（`check --decode`）。** 对读得出的事件，`check --decode` 还会列出 V10 模型中没有任何类读取的字段，`@Upgrade` 留下的也包括在内：每个 9.x 事件类型按类别打印一行 `PROBLEM decode:`，每个字段连同它的类只列一次，并且检查失败（退出码 `1`）。导入会完整保存载荷，具体后果视记录而定：
  - *当前修订号事件：* 缺少字段算出的状态是不完整的，快照表一直处于重建中（查询答复 `Wow-Freshness: rebuilding`）；若类型声明了 `@Access` 属性，还会暂不推导 `@Access` 属性（[写入快照](#_6-write-the-snapshots)）。
  - *旧修订号 `@Upgrade` 留下的字段：* 重放升级旧记录时不会把快照标为不完整，快照按完整计，但每次读取都会静默丢弃这些多余字段的值。请在 `@Upgrade` 中移除该字段、增加读取它的属性，或在对应类上用 `@JsonIgnoreProperties("field")` 点名。
  - *直接映射到 `wow.lifecycle.*` 事件且带多余字段：* Wow 自带的生命周期事件类无法自行加注解——请改为将该 9.x 事件映射到 V10 领域事件类（读取这些字段或在类上用 `@JsonIgnoreProperties` 点名），再用 `lifecycle: { "to": "wow.lifecycle.<Event>" }` 组合生命周期事件（映射到 `OwnerTransferred` 时附加 `"fields": { "<9.x 字段>": "ownerId" }`，映射到 `SpaceTransferred` 时附加 `"fields": { "<9.x 字段>": "spaceId" }`）。

  导入之前逐个决定：在类上增加一个读取它的属性、在 `@Upgrade` 中移除它，或者在那个类上用 `@JsonIgnoreProperties("field")` 点名它；点名后它不再列出，这个名称以后也不会被挪作他用（[放弃或重命名字段](../guide/event-evolution#a-field-given-up-or-renamed)）。`@JsonIgnoreProperties(ignoreUnknown = true)` 没有点名任何字段，所以仍会列出。有两种字段 Jackson 不会说明，需要自己查找：V10 的类改为计算得出的属性在 9.x 存储的值；以及通过构造函数读取的类中，与 `@JsonUnwrapped` 成员并列的字段。
- **9.x 代码已删除的历史。** 按事件当年实际产生的作用映射（`draft-map` 无法自动分辨）：
  - *已删聚合（9.x 从不加载）：* 在 `excluded` 中排除（连同其 `PrepareKey`）。
  - *删除聚合事件（`AggregateDeleted` 或移除事件）：* 加上 `lifecycle: { "to": "wow.lifecycle.AggregateDeleted" }`（仅当类已删除且存储载荷为空时才直接映射到 `wow.lifecycle.AggregateDeleted`；若该 9.x 删除事件带有多余字段，请映射到只读历史 V10 领域事件并组合 `lifecycle: { "to": "wow.lifecycle.AggregateDeleted" }`）。绝不可 `retire`，否则聚合会保持存活。
  - *不改状态的事件（失败/通知）：* 标 `retire`。
  - *曾改状态但类已删的事件：* 在 V10 聚合加一个只读历史事件及 `onSourcing`（不由任何命令产出），保证快照比对一致。
  - *已删命令：* 映射到最接近的 V10 命令（仅作元数据保存）。
- **标签与请求头。** 在映射中用 `"tags": true` 映射 9.x 标签事件并映射全部标签键（[映射文件](../reference/migrate-data#tags)）。未映射标签键或目标属性存不下的值（标量出现多值、非 64 位整数或非布尔字符串，或 `STRING` 值超 2,048 UTF-8 字节，PostgreSQL 与 MongoDB 一样）会让 `check`、`import`、`tail` 全部报错。推导键按 9.x 快照检查，`check` 仅报警告，因为导入不写它的值：历史旧值由 `compare` 列出，而推导出超 2,048 字节的值时，V10 会拒绝那份快照和那次提交，所以切换前请缩短 9.x 状态里的值，或缩短 V10 模型由它推导出的值。`check` 还会对未列入 `headers` 的非框架 9.x 请求头报警告；`tail` 和 `import --final` 每次运行也会对遇到的每个未映射请求头告警一次并点名所在流，但不会停止——需保留的务必在导入前列出，已入库事件流不会重写。

## 3. 停止 9.x 的写入 {#_3-stop-9-x-writing}

停止入口流量，等待所有 9.x Kafka 消费者组延迟归零，再停掉所有 9.x 写节点与补偿服务。V10 不会接手 9.x 未消费完的积压。完整的排空与备份步骤见[切换](./cutover#the-offline-switch)第 1 步。

## 4. 导入 {#_4-import}

`import` 复检映射后，依次导入所有已映射聚合的事件流、已确认预留键与未解决补偿执行。

- **可断点续跑且幂等：** 进度按页记录在检查点中（[检查点](../reference/migrate-data#checkpoints)）。收到 `SIGTERM` / Ctrl-C 会在页边界安全停止（`STOPPED`），下次续跑最多重复当时在途的几页。在旧检查点上重跑会补导前次启动（或上次 `tail`）之后 9.x 新提交的流。追加幂等，按 9.x `(aggregateId, version)` 索引并行扫描 `readParallelism` 个 ID 区间。
- **时间戳语义：** 导入提交保留 9.x 的 `createTime` 作 `commitTime`（延续真实历史日期），并把导入时间记入 `wow.commit.written-at`，确保订阅滞后与定时器从导入时刻而非数年前起算（[从其他系统导入](../guide/importing#what-the-declared-time-changes)）。
- **修改映射必须换空目标库：** `import`（含 `--restart`）会跳过 V10 日志里已存在的流。若调整了映射（如补充生命周期或取消退役），请导入全新空库并重新比对。
- **预留键：** 9.x 永久键转为已确认预留，以[摘要](../guide/unique-keys#what-is-stored-of-a-key)形式存入映射指定的命名空间与租户范围。带 TTL 或已过期的键自动跳过；空键、畸形键、无主或跨多租户的键输出 `UNRESOLVED` 并跳过。`check` 会在导入前逐个列出它们以及 TTL 尚未到期的键。`compare` 把未导入的永久键逐个打印为 `DIFFERS` 并附原因、以 `4` 退出（在 9.x 改正键或改正映射的 `ownerId` 后运行 `import --restart`，或签字确认；所有者被映射排除的仅计数）。
- **未解决补偿执行：** 每条 `FAILED` / `PREPARED` 执行转为目标 V10 订阅下从失败版本起停放的聚合，保留重试状态与可恢复标记；无法安置或所在实例被映射排除的记为 `UNRESOLVED` 并跳过（`check` 会在导入前逐个列出；`compare` 仅计数不因此以 `4` 退出，切换前须逐个复核）。一旦 V10 已激活或运维修改过 V10 台账，默认拒绝覆盖，除非显式传 `--overwrite-compensation`（务必在激活 V10 前运行 `import --final`）。
- **数值与文本边界：**
  - *非有限数（`Decimal128` / BSON double 的 `NaN`、`Infinity`、`-Infinity`）：* 导入为字符串（`"NaN"`、`"Infinity"`、`"-Infinity"`），`Double`/`Float` 可读但 `BigDecimal`/整数/`Number` 会在重建状态时报错（用 `check --decode` 提前暴露）。负零（`-0.00`）规范化为 `0.00`。
  - *存成 double 的整数（`2.0`）：* 工具自身元数据兼容，但 V10 整数字段解码会拒绝 `2.0`——用 `check --decode` 找出并写 `@Upgrade` 或在 9.x 修正。
  - *PostgreSQL 拒绝的文本（`\u0000` 或超长索引键）：* `check` 会前置拦截，若检查后新写入则中止 `import`/`tail`；在 9.x 修正（流与快照）或排除后换新目标重导。

## 5. 比对 {#_5-compare}

`compare` 用 V10 模型将每个带 9.x 快照的聚合重放至快照版本，逐项核验：

- **规范化 JSON 状态**（忽略字段顺序，`null` 等价缺失，按数值比较含 `NaN`/无穷大，数组保序且计入 `null` 元素）；
- **删除标记、所有者与空间**；
- **访问属性（`$access.<attribute>`）**（9.x 快照标签转换结果与 V10 推导属性按集合规范化比对）；
- **快照版本完整性**，并对预留键与停放条目做双向核对。

发现差异时打印聚合、版本与字段明细（退出码 `4`）：

```text
DIFFERS example-service.order (0)/0VY3GwaK4OmV00E v4: paidAmount: 9.x 25.00, V10 20.00
```

重建或解码失败的实例打印 `FAILED`，不计入已比对数，全部跑完后以 `1` 退出（修好模型、`@Upgrade` 或 9.x 快照后重跑 `compare`，或排除该实例）：

```text
FAILED example.cart/(0)/0VY3GwKq4OmV001, the 9.x instance example-service.cart/(0)/0VY3GwKq4OmV001 v4: example.cart/(0)/0VY3GwKq4OmV001 v4: the event example.cart.CartItemRemoved@1 does not read: …
```

非实例级故障（如存储权限丢失、连接不可用）会立即中止并返回对应退出码（存储不可用为 `5`），下次续跑该实例。报告会明文打印 [`@Sensitive`](../guide/queries#where-masking-stops) 字段，请按数据库同等密级保管输出文件。

**校验最新快照之后的事件流。** 在 9.x `version_offset` 策略或无快照场景下，仅比快照会遗漏尾部提交。`compare` 会额外核对自导入启动以来（减去 `lookbackMillis`，截至追尾检查点前 `final.lookbackMillis`；若无活跃追尾则扫至 9.x 末尾）的新增 9.x 事件流，漏导时打印 `MISSING`（退出码 `4`）：

```text
MISSING view-store.view t0/0VZwlu3X00016xF v4: 9.x stream 0VZwlu3X00016xG (command 0VZwlu3X00016xH), committed at 2026-11-03T22:33:01.200Z, is not in the log, which holds v3
```

切流前用回看到最早漏导提交的 `tail --once` 或 `import --restart` 补齐。

**高效、准确比对的实用要点：**

- **对齐 9.x 时区：** 若领域状态依赖 `ZoneId.systemDefault()` 转换日期，务必用 9.x 同款时区（`-Duser.timezone` 或 `TZ`）运行 `compare` 及 V10 服务。
- **抽样快速迭代：** 使用 `compare --sample 10` 固定抽样 10% 实例加速排查。
- **增量复比：** 完成首次全量比对后，后续运行只重比 9.x 快照（`snapshotTime` 减 `final.lookbackMillis`）、9.x 新提交、V10 新日志或上次差异/失败列表中有变化的实例，同时全量核对预留键与停放条目。一旦映射、Manifest、类路径、抽样率、时区或工具版本有变（或差异/失败超 1,000 条、PG 检查点遇到含 `\u0000` 失败 ID、缺少提交时间索引、新快照不可读），工具自动回退全量比对并说明原因（`compare --restart` 可强制全量）。切流前必须跑通最终 `compare` 并签字确认。
- **差异归类与签字：**
  - *形状差异：* 按设计存在的结构差别（新默认值、旧快照冗余字段、字符串/数值精度）→ 核实后加入 `state.ignore`（改名字段入 `state.fields`）。
  - *环境差异：* 未追平的 9.x 写入、时钟字段、时区错配 → 修正条件后重跑消除。
  - *真实差异：* 丢了事件效果、漏了删除或逻辑漂移 → 修正映射/代码，或由领域负责人签字确认。

## 6. 写入快照 {#_6-write-the-snapshots}

`snapshot`（或 `import --snapshots`）为每个导入聚合生成最新版本的 V10 快照，确保切流瞬间查询即有数据，并同步为实例历史盖上访问属性（[7. 访问属性](#_7-the-access-attributes)）。

- **增量追赶：** 首次遍历完成后，再次运行仅重写 V10 日志新增条目的实例（`snapshot --restart` 强制全量）。两者都不会覆盖已有同版本快照（模型变更需另行重建）。MongoDB 上若在读水位时有在途追加落在该位置之下，旧快照保持不变，节点加载时自动重放尾部日志。
- **单实例失败追踪：** 重建失败或超存储限制的实例输出 `FAILED` 并记录（每聚合最多 1,000 条），命令以 `1` 退出且不标记访问遍历完成；下次运行先重试失败实例再追赶（超 1,000 条或 PG 检查点遇含 `\u0000` ID 时触发全量重扫）。存储/客户端级故障直接中止并支持续跑。
- **含未读取字段的快照：** 当前修订号事件里有 V10 模型中没有任何类读取的字段时，`snapshot` 仍会写入快照并标为不完整，没有其他失败时以 `0` 退出。每个聚合打印一行 `WARNING`，给出不完整快照的数量和字段名称（最多 128 个）；后续追赶运行即便本轮没有新的不完整快照，只要快照表中仍留有早先的待重建行，也会按类型打印一行 `WARNING`。在每个字段都由属性读取，或在它的类上用 `@JsonIgnoreProperties("field")` 点名，并且使用该模型的 V10 节点重写这些快照之前，快照表一直处于重建中（`Wow-Freshness: rebuilding`）。`check --decode` 会在导入之前找出这些字段（以及不会把快照标为不完整的 `@Upgrade` 残留字段，见[检查映射文件](#_2-check-the-map)）。
- **百万级实例并发调优：** 每个长耗时步骤都会输出速率、进度/ETA 及 `worker time:` 分阶段耗时：
  - *`snapshot` 与 `compare`：* `read log` / `save snapshot` 占大头且目标库有余量时，调高 `concurrency`（PostgreSQL `target.poolSize` 至少设为 `concurrency` 的 2 倍）；`replay` 占大头时增加工具 JVM CPU 核数。
  - *预留键：* 网络往返主导 `tenants 9.x`、`lookup V10` 或 `confirm V10` 时，增大 `pageSize`（如 `500`–`1000`；超出 `1`–`100000` 的值，所有命令都会拒绝）。
  - *事件流：* 9.x 在线期间 `readParallelism` 保持 `1`–`2` 保护线上尾延迟；9.x 停写后若 `read 9.x` 仍是瓶颈再调高。
  - *跳过离线 `snapshot`：* 对数百万实例、离线写快照需耗时十余小时的类型，可交给 V10 节点自带 `wow.snapshot` 订阅后台回填（[新的快照存储](../operate/replay#a-new-snapshot-store)）。追平前快照查询返回 `rebuilding`，命令重放日志加载，访问属性由节点后台补盖。

## 7. 访问属性 {#_7-the-access-attributes}

`import` 已将打上的标签写入对应领域事件，但导入的原始事件流本身不带访问属性盖章，直到 `snapshot` 按各实例最新状态为整段历史盖章（与 V10 节点的访问遍历一致，见[重建与重放](../operate/replay#access-attributes)）：

- **标记遍历完成：** 映射到同一 V10 类型的全部 9.x 聚合零失败完成 `snapshot` 后，工具为当前访问模式登记遍历完成（`wow.access.walk.pending` 为 `0`）。V10 节点启动后无需重复全扫（除非模型访问模式改变），后续零星未盖章流由内置 `wow.access` 订阅补盖。
- **字段未读取时暂不推导：** 对声明了 `@Access` 属性的类型，`snapshot` 不会从不完整快照的状态推导属性：快照保留它最后一条流已有的属性，没有则为空，它的流也不盖章。随后 `snapshot` 不登记该类型的访问遍历完成，并打印原因；表中仍有之前运行留待重建的快照时也是如此；若此前干净的运行已为当前访问模式登记过遍历完成，`snapshot` 会输出告警，说明未盖章的流将留待 V10 节点读全字段后由 `wow.access` 补盖。每个字段都已读取或点名之后，V10 节点会重写这些快照并补盖历史。没有 `@Access` 属性的类型照常盖上所有者与空间，并登记遍历完成。
- **未盖章期间的查询可见性：** 未盖章的导入流暂不出现在受访问策略约束的 `events` 查询、无策略时按所有者/空间维度的 `events` 查询，以及未声明租户级的无所有者调用方查询中（已声明租户级的整租户 `events` 查询、状态读取、完整快照查询及按版本/时间/trace 查询均不受影响；声明了 `@Access` 的类型若有不完整快照且其最后一条流没有访问属性，该快照不带任何访问属性，在 V10 节点重写前不会出现在受访问策略约束的快照查询中）。
- **开销与跳过 `snapshot` 时的回退：** 盖章随 `snapshot` 同并发执行（演练时一并计时）。若未完成 `snapshot`，V10 节点在启动/激活后由单节点按 `wow.access.walk-share`（默认占用日志库 25% 时间）后台补盖（完成前 `wow.access.walk.pending` 为 `1`；例如 50,000 个订单在单 PostgreSQL 不限速时约需 3–4 分钟）。建议运行 `snapshot` 避免切流后节点背负补盖负担。

## 8. 启动 V10 并切换流量 {#_8-start-v10-and-switch-traffic}

1. **启动 V10 节点。** 本上下文的 Saga 与反应器从导入记录的切换点之后启动，绝不对 9.x 历史重复触发（即使回滚后二次切换亦然）；投影从头读取日志构建读模型。传输 Sink 发布导入历史时会附带导入标记，对端 Saga/反应器自动跳过，对端投影照常构建（[发布与消费事件流](../guide/published-streams#history-imported-from-9x)）。
2. **切换流量并迁移外部 Kafka 消费者**至 V10 发布的事件流（不提供 9.x 格式 Sink）。

多服务群协同、待机激活顺序、主题创建与验证关卡见[一个窗口](./cutover#one-window)。注意导入后首次启动因分区追赶耗时较长（请在演练中实测），且停放聚合重试时会从失败版本起重放流，处理函数须保证幂等。

## 大型系统的在线迁移 {#online-cut-over-for-large-systems}

当全量导入超出可停写窗口时采用在线模式：9.x 正常服务期间完成历史导入与追尾，仅在最后增量遍历时短暂停写。完整的服务群编排与待机激活流程见[在线切换](./cutover#online)。

### 在 9.x 服务时导入 {#import-while-9-x-serves}

完成步骤 1、2 后，在不停止 9.x 的前提下直接运行 `import`（步骤 4）。每次从头运行的导入会自动与 9.x 新释放的键及已解决的补偿执行对账。

### 追尾 9.x 写入 {#follow-9-x}

`tail` 按 `(createTime, _id)` 持续追踪导入之后 9.x 的新提交，每轮往回多看一个回看窗口（默认 5 分钟）捕捉延迟可见提交，重叠部分由 V10 日志版本唯一键去重。

- **索引前提：** 9.x 默认没有 `(createTime, _id)` 索引。建议由 9.x 库负责人提前建好（只读账号必需），或开启 `source.createCommitTimeIndex`；缺少索引时 `tail` 拒绝启动并打印建索引命令。
- **异常 `createTime` / `_id`：** 缺失或非时间型 `createTime` 会点名中止当前轮（在 9.x 修正，或排除后换新目标）。不支持 `createTime` 为数组的流：当数组里含有一个旧数字时，`tail`、`import --final` 和 `compare` 的覆盖检查会略过它，由 `check` 或 `import --restart` 找出并拒绝。日期型 `createTime` 或非文本 `_id` 每轮最多重复读取 `pageSize` 条。
- **终轮前停止追尾：** 让 `tail` 持续运行至 9.x 停写（`tail --once` 仅跑一轮）。执行 `import --final` 前先停止 `tail`（Kubernetes 上删除其 Deployment）以释放检查点租约。

### V10 待机 {#v10-on-standby}

双跑期间以 [`wow.node.standby`](../reference/configuration)=`true` 启动 V10 节点。待机节点可承接导入数据的读取与查询、以 [`wow.node.standby`](../reference/error-codes)（503）拒绝全部命令，且不运行任何订阅、重试或定时任务，保证切换前 V10 零提交。

仅在 V10 节点停止或待机时执行 `import`/`tail`。若待机节点提前建表并将空类型的访问遍历记为完成，`import`/`tail` 写入首批流后会自动接管该遍历，确保激活后由节点补盖（已运行节点则由 `wow.access` 订阅补盖）。

### 在双轨运行期间比对并写快照 {#compare-and-snapshot-during-the-dual-run}

初次导入完成且 `tail` 追平后，在双跑期间执行完整 `compare` 与 `snapshot`，提前审阅并签字确认所有差异种类，使切换窗口只处理增量变更。

### 切换 {#the-cut-over}

1. **排空全部 9.x 消费者组后，停止 9.x 写入与补偿服务**（步骤 3）。
2. **终轮增量导入：** 先停 `tail`，再执行 `import --final`（跑完最后一轮追尾并重扫预留键与补偿执行）。若 `tail` 未能连续运行，`import --final` 会拒绝写入，此时改跑 `import --restart`。
3. **增量 `compare` 与 `snapshot`**（步骤 5、6），仅覆盖双跑之后的变更。
4. **激活全部 V10 节点：** 在内部端口调用 `POST /wow/node/activate`（头 `Wow-Service: <服务名>`，体 `{"by": "...", "reason": "..."}`；通过 `GET /wow/node/standby` 查询状态）。节点加入租约组即开始受理命令；投影随后按每节点最多 [`wow.subscription.max-catch-ups`](../reference/configuration)（4）个分区限速追赶，确保线上命令保有存储余量。
5. **切换流量并迁移外部消费者**，并在扩容或下一次发布之前从配置中移除 `wow.node.standby`（[迁移切换时的待机](../operate/topology#standby-for-a-migrations-cut-over)；[在线切换](./cutover#the-online-switch)）。

## 回滚 {#roll-back}

V10 产生任何提交之前，直接把流量切回 9.x 即可。一旦 V10 有写入，`export` 可把具备 9.x 映射的新增事件流反向写回 9.x 存储。

**不可回头边界：** 只要 V10 写出了超出映射 `toRevision` 的升级事件、V10 新增的事件或聚合类型、由多个 9.x 聚合合并而成的 V10 聚合、超出 BSON `Decimal128` 精确范围的小数（超过 34 位有效数字或指数超出 `[-6176, 6111]`）、聚合流中的 `wow.schedule.ScheduleSet`/`ScheduleCancelled`、未映射的删除/恢复事件（`default_aggregate_deleted` / `default_aggregate_recovered`）、与映射中已改名的 9.x 字段同名的字段（映射把另一个 9.x 字段改成了这个名字，或它是标签事件写入的访问属性，则不算）、9.x 的 `tags` 无法原样还原的访问属性、9.x 修订号全被映射分给其他事件的事件、缺少映射所组合的生命周期事件的领域事件、把同一个 ID 用在同一 9.x 聚合名下两个租户或上下文的实例上，或在映射排除的 ID 上写了流，`export` 回滚窗口即刻关闭（[不再轻易回头的那一刻](./cutover#the-point-of-no-easy-return)）。

1. **停止 V10 写入**（保持 9.x 停止）。
2. **运行 `export --dry-run`。** 逐个上下文输出 V10 共有多少条流、其中 9.x 合计缺少多少条，各聚合在 V10 中的流总数，以及 `VERDICT`：直接切回、导出 N 条流，或无法回滚。出现 `REFUSED`（V10 独有类型，或 9.x 会读成别的意思的事件）或 `CONFLICT`（9.x 或 V10 中另有一条 9.x 聚合名、ID 与版本都相同的流，或 ID 已被映射排除）会直接中止且不写数据。有 `REFUSED` 时，判定会给出窗口关闭的时刻；只有 `CONFLICT` 时，判定只说明原因，不带时刻。每个上下文每类冲突最多列出 20 条，再给出冲突流的总数。待写回的流超过 262,144 条时，扫描会用临时文件排序它们的键（每条流 52 字节，归并时最多再占一倍）：若因空间不足失败，用 `-Djava.io.tmpdir=<目录>` 换一个目录。
3. **运行 `export`。** 可断点续跑、幂等地将缺失流写回 9.x，并核对两端流数量一致（不一致时退出码 `4`）。
4. **启动 9.x 前手工对账非事件流状态：** 按[切换 → 回退](./cutover#roll-back)还原 V10 预留/释放的键，并结清已解决的 Saga/处理器补偿条目（仅事件流可导出，9.x 不会把导出流发往总线；非有限数按字符串写回，负零写回为零）。
5. **重启 9.x**（9.x 快照会在聚合下次写入或手工重建时刷新）。

## 分片 MongoDB {#a-sharded-mongodb}

`migrate-data` 经由 `mongos` 路由透明读写分片 9.x 源集群与分片 V10 目标集群。

### 支持什么 {#what-is-supported}

- **源集群：** `source.uri` 指向 `mongos` 路由（`mongodb://mongos-1,mongos-2/`），保持默认主节点读偏好以确保续跑与追尾读到最新提交。路由会自动过滤迁移中的孤立文档，均衡器无需关闭。每个 `<aggregate>_event_stream` 需具备 `(aggregateId, version)` 索引（`export` 要求唯一）；9.x 常见的 `{aggregateId: "hashed"}` 分片键可保持索引唯一。
- **目标集群：** `target.uri` 指向 `mongos` 路由。工具在首次写入时自动建集合并按 V10 节点同款分片键分片（[分片集群](../operate/mongodb#sharded-clusters)）：日志按 `{partition: 1}`（空集合时按分区预拆分并分散到各分片）、快照按 `{tenant_id: 1, aggregate_id: "hashed"}`、预留键按 `{tenant_id: 1, key_digest: "hashed"}`（检查点、租约与失败台账不分片）。账号除目标库 `readWrite` 外需具备 `clusterManager`（或目标库 `enableSharding`、`splitChunk`、`moveChunk`，`config` 库 `find`，以及集群 `listShards`）。
- **与节点对齐 DDL 与分片设置：** 将节点 `wow.mongo.sharding` 与 `wow.ddl` 分别映射到 `target.sharding` 与 `target.ddl`（[配置文件](../reference/migrate-data#configuration-file)）。`sharding: none` 创建非分片集合；`ddl: validate` / `none` 不建集合，遇到缺失、无格式记录或分片键不符的集合直接拒绝（[MongoDB](../operate/mongodb#the-collections)）。

### 演练过什么 {#what-was-rehearsed}

`ShardedMigrationTest` 在仓库分片集群（2 个三节点分片 + 2 个 `mongos`，MongoDB 8.0.38：`test/mongo-cluster/cluster.sh up sharded`，随后 `./gradlew :migrate-data:integrationTest -Dwow-test.mongo.url=$(test/mongo-cluster/cluster.sh url sharded)`）上覆盖了 `check`、`import`、`import --restart`、`compare`、`snapshot`、`export`，以及 `TargetDdlShardingTest` 的全部 `sharding`/`ddl` 组合。目前尚无真实生产 9.x 分片集群完成迁移，请务必先演练你的实际拓扑。

### 运维需重做的事项与时机 {#what-the-operator-redoes-and-when}

- **停用 9.x 分片脚本。** 推荐保持 `sharding: auto` 在集合为空时自动分片。若需手工分片（`sharding: none`），请在 `import`/`snapshot` 之后、切流之前执行（日志需建 `{partition: 1, _id: 1}` 索引，因为部分唯一索引不能作分片键，再用带 `forceJumbo` 的 `moveChunk` 分散分区并在演练中计时；见 [#6479](https://github.com/Ahoo-Wang/Wow/issues/6479)）。切勿在 Wow 之外预先创建 V10 集合。
- **按 V10 字段名重建自定义快照索引：** 在 `snapshot` 完成后（在线模式在双跑 `snapshot` 后）、切流前创建。V10 已自带快照主键及未删除记录上的 `{tenant_id, owner_id, _id}`、`{tenant_id, space_id, _id}`，仅需在 `wow_snapshot__<context>__<aggregate>` 上重建业务查询索引：

  | 9.x | V10 |
  | --- | --- |
  | `_id` | `aggregate_id` |
  | `tenantId` | `tenant_id` |
  | `ownerId` | `owner_id` |
  | `spaceId` | `space_id` |
  | `firstEventTime` | `first_event_time` |
  | `eventTime` | `last_event_time` |
  | `tags` | `access`（各标签按映射挂在对应属性下） |

  （`state` 内部路径与 `deleted` 名称不变。）
- **事件流索引：** 9.x 事件流索引不迁移；仅在 9.x 侧为追尾创建 `(createTime, _id)` 索引（[追尾 9.x 写入](#follow-9-x)）。

## 限制 {#limits}

- 仅读取 9.x **MongoDB** 事件存储（Redis/Elasticsearch 事件存储及 ES 补偿库需先在 9.x 内迁至 MongoDB）。
- Saga 派生命令仅保留链根作因果（受限于 9.x 存量记录）。
- 无 9.x 快照的聚合无法比对；`compare` 会报告覆盖比例。
- 每个 V10 日志存储需独立运行一次 `migrate-data` 并配备仅包含该库聚合的映射文件。
- 导入吞吐主要受流数量与存储往返延迟而非事件条数约束——请按演练中各聚合的实测耗时而非总事件数规划切换窗口。
