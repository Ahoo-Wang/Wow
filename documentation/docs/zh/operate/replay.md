---
title: 重建与重放
description: 从日志（唯一的事实）重建读模型和快照：从头开始的新订阅、按修订号或按请求重建快照，以及开始记录访问属性之前写入的流的访问属性。
outline: deep
---

# 重建与重放

**事件日志是唯一的事实**——读模型、快照、检索索引与 ClickHouse 数仓全部由日志派生，可在**不写迁移脚本、不停服**的前提下在线重建。也正因如此，Day-2 的数据结构演进、存储迁移与故障恢复都能作为常规后台任务平滑完成，而无需高风险停机窗口。

## 我需要哪种重建？ {#which-rebuild-do-i-need}

| 场景 | 重建机制 | 是否停服 | 操作章节 |
| --- | --- | --- | --- |
| 新增或重构投影读模型 | 以新订阅名（`@Name`）部署并写入新表/新索引 | 否 | [读模型：一个新订阅](#a-read-model-a-new-subscription) |
| 聚合状态结构变更 | 提高 `@AggregateRoot(stateRevision = n)` 并滚动发布 | 否 | [快照：提高状态修订号](#snapshots-raise-the-state-revision) |
| 修复个别异常快照 | 调用 `POST …/wow.snapshot.rebuild-snapshot` 传入聚合 ID | 否 | [快照：按请求重建部分快照](#snapshots-rebuild-some-on-request) |
| 迁移快照存储或加配 ES 查询副本 | 按 `.query.snapshot.store` → `.snapshot.store` 切换 | 否 | [新的快照存储](#a-new-snapshot-store) |
| 快照表被误删或清空 | 提高 `.snapshot.generation` / `.query.snapshot.generation` | `auto`/`validate` 不停服；`none` 需短暂停节点 | [重新填充：提高它的代数](#fill-it-again-raise-its-generation) |
| 新增访问属性或修改派生公式 | 自动触发访问遍历（改公式时提高 `accessRevision`） | 否 | [访问属性](#access-attributes) |
| 重建 ClickHouse 数仓表 | 删除不匹配的表并调高 Sink 代数 | 否 | [数仓](#the-warehouse) |
| 保留日志全量重建派生存储 | 删除快照/ES/ClickHouse 派生存储并调高各自代数（保留 `wow_log__*` 与 Saga/Reactor 检查点） | PostgreSQL/Elasticsearch/ClickHouse 在 `auto`/`validate` 下不停服；MongoDB 快照或 `ddl: none` 需短暂停节点 | [保留日志的全量派生存储重建](#log-preserving-full-derived-store-rebuild) |
| 重放因处理失败被停放的聚合 | 修复根因后在 ops 控制台或 `/wow/ops/parked` 重试 | 否 | [停放的聚合](#parked-aggregates) |

## 读模型：一个新订阅 {#a-read-model-a-new-subscription}

投影的消费进度由其订阅检查点记录，因此重建读模型只需给投影分配一个全新的订阅名：

1. **以新名称部署**（新类或 `@Name`），并指向新表或新索引。没有历史检查点的投影会自动从日志开头回填全量历史。
   - 若希望从特定时刻起回填，可将 `wow.subscriptions.[<context>.<processor.function>].start` 设为目标时间点：首次启动时，各分区会从头扫描（不触发处理逻辑）直至找到第一条写入时间不早于该时刻的条目，随后依次处理其后的每一条记录（无论写入时间）。扫描与分区的其他工作并行，期间节点照常启动并接收命令；扫描结束前，积压始终大于 `0`，进度始终为 `0`，因此第 2 步的判断同样适用。
2. **等待追平：** 确认 `wow.subscription.backlog` 降至 `0`、`wow.subscription.progress` 达到 `1`，且该订阅下没有停放的聚合（被停放的聚合在准入时会被越过，所以仅积压归零并不说明每次提交都已写入）。
3. **切换读流量**至新表或新索引。
4. **下线旧投影**并清理旧存储。由于删除订阅在 Manifest 中属于破坏性变更，确认差异列表中仅有此项后，运行 `updateWowManifestBaseline -Pwow.manifest.allowBreaking` 更新基线。

切换完成前新旧读模型并行运行，业务读取永远不会看到构建了一半的半成品数据。读取另一个上下文已发布事件流的投影从该主题仍保留的最早记录开始，而不一定是全部历史：主题的保留期由发布方设定（[读取其他上下文的事件流](./kafka#reading-other-contexts-streams)），因此在删除旧存储之前，先将新存储与旧存储进行比对。Reactor 与 Saga 默认不会以这种方式重放：新部署的 Reactor/Saga 从日志**末尾**开始，避免重复执行历史副作用或命令。

## 快照：提高状态修订号 {#snapshots-raise-the-state-revision}

当已有快照无法再反序列化为新状态，或缺少新派生的状态字段时，提高聚合的 `@AggregateRoot(stateRevision = n)` 并直接发布（[演进事件](../guide/event-evolution#change-the-state-s-structure)）。服务会在后台原地重建全部快照：

1. **滚动升级期间的纪元隔离。** 新修订号节点以修订号 `n`、单调递增认领纪元 `epoch` 及 `accessSchema` 声明快照表；旧修订号节点仍按旧版本写入，存储层会阻止其覆盖已重建的新快照，并将旧纪元写入或被拒写入标为待重建以保持表处于重建中。每次重写都通过四字段标签 CAS（`version`、`epoch`、`schemaFingerprint`、`staleVersion`）执行，避免覆盖并发写入。
2. **单节点后台逐页重写。** 同一时刻仅由一个节点从日志逐页重写快照（若仅访问模式变化且存储状态修订号一致，则单次读行直接从状态派生新属性，无需重放日志）。若某条快照缺少该重写节点尚不认识的事件字段，节点会跳过它并保持表处于重建中，交由认识该字段的版本接手（[旧节点怎样对待新字段](../guide/event-evolution#what-an-older-node-does-with-a-new-field)）。
3. **干净全表扫描后原子封口。** 当从首个键起的一轮完整扫描仅剩已停放快照（且无缺字段快照），且不再存在其他状态修订号或访问模式的存活节点时，节点通过整条表记录 CAS（含 `marks` 标记计数）原子封口：
   - 扫描期间任何并发标记都会递增 `marks`，导致封口 CAS 被拒并从首个键重新扫描。
   - 封口成功后，重建正式完成，节点记录日志 `The snapshots of <type> in <store> are rebuilt at epoch <e> (state revision <n>).`
   - *混跑期可见性：* 在混跑期以及仅访问模式变化的快照重建期间，快照查询持续返回 `Wow-Freshness: rebuilding` 直至表封口完成。若状态结构已变化而未提高 `stateRevision`，只要快照表中仍有旧形态快照，查询就会报告 `Wow-Freshness: behind`（启动时及每小时检查），提高 `stateRevision` 重建封口后立即恢复 `current`。
4. **处理无法重写的异常快照（单聚合停放）。** 个别损坏聚合不会拖垮整张表：
   - 历史无法重放（事件不可读、溯源函数抛异常）、因自身数据被存储拒绝重写或日志中无流的快照，会被停放在失败台账 `wow.snapshot.rewrite`（非默认快照存储为 `wow.snapshot.rewrite:<store>`）下，记一次日志（`The snapshot-rewrite of <type> skipped <aggregate> (<reason>)`），并计入 `wow.maintenance.skipped`（`kind = snapshot-rewrite`）。
   - 存储宕机、过载或响应慢**不会**停放聚合：当前轮次暂停，下一轮从断点继续。
   - 只剩已停放快照（且无缺字段快照）时，表即标为已重建；只要 `wow.snapshot.rewrite`（或 `wow.snapshot.rewrite:<store>`）中仍有该类型的停放条目，快照查询会持续返回 `Wow-Freshness: behind`。停放条目全部解决后（或被跳过且该快照已处于当前状态形态时）恢复 `current`（若表封口后才通过重试重写了旧形态快照，`behind` 会在下一次每小时形态检查或节点重启时清除；若被跳过的快照仍停留在旧状态形态，查询会继续报告 `behind`：因重放或存储写入失败停放的，修复缺陷后按请求重建该聚合，并在下一次每小时形态检查或节点重启后恢复 `current`；若因 `The log holds no stream of it.` 停放，按请求重建会原样保留该快照——确认日志完整后应优先重试该停放条目以删除孤立快照，若已跳过则提高 `stateRevision` 使重建重新停放后再重试，或删除快照表并提高其代数）。停放快照保持旧修订号原样：查询像返回普通未重写快照一样返回它，而命令会回退重放日志并在同样位置失败。
   - 停放条目**不会**自动重试（[停放的聚合](#parked-aggregates)）。部署修复版本后，手动重试该条目即可按表修订号重写并解决（若在非声明修订号节点上重试，会交由对应版本节点处理）；选择跳过则会关闭台账条目，但快照仍保持未重写状态且跳过计数不减。

## 快照：按请求重建部分快照 {#snapshots-rebuild-some-on-request}

因缺陷修复等原因需要重写指定聚合的快照时，可直接发起按需重建请求：

```bash
curl -X POST "http://<service>/<context>/<aggregate>/wow.snapshot.rebuild-snapshot" \
  -H "Content-Type: application/json" \
  -d '{"ids": ["SO-261031-1", "SO-261031-2"]}'
```

该路由将系统命令 `wow.snapshot.RebuildSnapshot` 送入标准准入链路并由授权器鉴权；除非配置了处理 Wow 运维命令的授权器，公开端口默认返回 `403 wow.auth.forbidden`（[授权命令](./security#authorize-commands)）。随后内置订阅会从日志重写所有指定聚合的快照，并同步写入各目标快照存储。历史无法重放或被某存储拒绝写入的 ID 会按存储停放在对应的 `wow.snapshot.rewrite` 订阅下（非默认存储为 `wow.snapshot.rewrite:<store>`，[快照：提高状态修订号](#snapshots-raise-the-state-revision)），同批次其他 ID 正常完成。

## 新的快照存储 {#a-new-snapshot-store}

无论将聚合类型的主快照存储切换到新存储（`wow.snapshot.store` 或 `wow.aggregates.[<context>.<aggregate>].snapshot.store`），还是新增查询副本（`.query.snapshot.store`，如在 PostgreSQL 旁接入 Elasticsearch），首次写入该存储时都会从日志开头自动回填：

- 全新存储自身的快照订阅从日志开头起步；
- 若目标存储的订阅早已推进过开头（含默认存储），或在滚动重启期间仍有存活节点尚未写入该存储，系统会为该聚合类型单独启动一次回填订阅，待回填与该存储自身的订阅均追平后自动停止。
- 回填期间，该类型的快照查询会返回 `rebuilding`，未命中快照的命令自动重放日志，旧存储保持不动。

**在共享存储上限速大规模回填：** 默认情况下，回填按各存储自身的并发度全速运行。当多个服务在共享数据库上同时重建大量历史时，可按**每节点、每限界上下文**配置限速：`wow.snapshot.backfill.max-concurrent-writes`（同时在途的回填写入请求数，`0` 表示不限制）、`wow.snapshot.backfill.write-rate`（平均每秒实际写入的快照数，允许最高 `slots × wow.snapshot.write-batch` 的突发量，`0` 表示不限制）以及 `wow.snapshot.backfill.write-share`（每个活跃写入槽平均占用存储墙钟时间的比例，范围 `0.001`–`1.0`，存储变慢时自动退让）。按共享数据库总预算配置时请除以节点数，且 `write-rate` 必须高于该节点上正在回填类型的新提交速率，否则回填无法追平并会持续停留在 `rebuilding`。这些配置同时约束专用回填订阅以及全新存储/查询副本追平前的初始回填（包括回填期间该类型的新提交），而不影响已追平类型的稳态实时快照写入。启用任一限速项时，每节点每上下文同时进入处理中的回填条目上限为 `slots × wow.snapshot.write-batch`（`slots` 为 `max-concurrent-writes`；仅配 `write-share < 1.0` 时为 `1`；仅配 `write-rate > 0` 时为 `2`）；限速等待发生在处理尝试超时之前（不会因等待而超时停放），但在慢存储上将 `max-concurrent-writes` 设得过低可能会在活跃批次等待写入许可期间略微延长分区交接耗时。

**切换主快照存储建议分两步：** 命令的默认等待直到聚合类型**自己**的主快照存储写入提交后才结束，若一步切换，新存储追平前默认等待可能超时（命令本身已提交）。稳妥做法：

1. 先将新存储配为 `.query.snapshot.store`，等待快照查询不再返回 `rebuilding`（若该类型原本已有查询副本，保留原配置即可一步切换）。
2. 再将其设为 `.snapshot.store`。第二步宜用聚合类型专属配置项，而非全局 `wow.snapshot.store`：副本所在存储升为默认存储后改由另一个订阅写入，它的表会从副本停下的位置再填一次，填完前查询返回 `rebuilding`。

**切回曾经用过的存储，或恢复某个聚合类型：** 类型改存别处期间的提交，原存储里没有；回滚到没有该类型的版本期间的提交，它的表里同样没有。Wow 会记录哪个快照订阅在写哪张表，因此无需手工调高代数：第一个重新写入该表的节点会将其标为 `rebuilding`，打印一条警告（`may miss commits`），并从日志回填——只要该存储的订阅已有检查点或仍有存活节点不具备该写者，就升到下一代启动专用回填；若其订阅尚无检查点且无异构存活节点，则在当前代数下由该存储自身的订阅从头追平。

- **部分回滚之后，请重启每个节点。** 已在运行的节点不会在自己持有的分区上执行新的回填，所以在它们逐一重启或停止之前，表会一直是 `rebuilding`；警告里会列出这些节点。
- **仍有节点不认识该类型或写入别的存储时，不会标记追平。** 只要该上下文还有其他存活节点没有该类型、关闭了快照或把它写往别的存储，该表就不会被标为追平。
- **回滚到早于此记录机制的旧版本不会被记下。** 旧版本不会改写这些记录行，行仍保持在写状态；再次升级回来后，请手工调高 `snapshot.generation`（查询副本为 `query.snapshot.generation`）来回填（[重新填充：提高它的代数](#fill-it-again-raise-its-generation)）。
- **不要让两套存储配置长期并存**（滚动重启期间除外）：它们各自只写自己的存储，另一套配置每启动一次，就会再填一次自己的表。
- **给默认快照存储改名等于换到另一个存储**，它的表会重新填充。
- **首次启动带有此记录的版本时，按现状接受已回填完成的表；** 若某张由 `SUBSCRIPTION` 填充的表尚未回填完成，且此时另有存活成员不具备该写者，则自动切换到新一代回填。在此记录之前已留下的缺口，仍需调高代数来补（[重新填充：提高它的代数](#fill-it-again-raise-its-generation)）。

## 在记录之下被删除的快照表 {#a-snapshot-table-removed-under-its-record}

各存储均先建出快照表（Elasticsearch 索引、PostgreSQL 表或 MongoDB 集合），再将其登记到 `wow_snapshot_table`，此后不再静默重建。一旦记录仍在而物理表消失，Wow 会拒绝返回残缺或空白查询结果：

- **查询被拒绝：** 返回 `409 wow.query.dataset-unavailable` 并说明类型与原因（节点日志标明具体存储）。
- **命令与强一致状态读取不受影响：** 自动回退重放事件日志。
- **写入安全跳过：** 快照订阅跳过该类型条目而不停放聚合；[按请求重建](#snapshots-rebuild-some-on-request)与提高状态修订号也不会向其写入或标记已重建。
- **错误日志与 `removed` 标记：** 节点在启动及发现缺失时打印 `ERROR`（写明类型、存储与需调高的代数配置项，见[下文](#fill-it-again-raise-its-generation)），并将表记录标记为 `removed` 广播给所有节点。
- **仅放回物理表不会恢复服务：** 无论是手工建回还是从备份恢复，一旦登记为 `removed`，必须调高代数从日志全量回填才能重新对外服务（`ddl: none` 例外，见[下文](#fill-it-again-under-ddl-none)）。

**各后端的发现机制：**

- **PostgreSQL 与 Elasticsearch：** 启动后首次访问时发现，或在运行中第一条命中缺失表/索引的语句处发现（写入、查询或 PostgreSQL 加载）。不停放聚合，也不自动重建。
- **MongoDB：** 在下一次读取表记录时发现（`wow.snapshot.maintenance-interval` 维护轮次、按需重建、访问遍历或原地重建分页读取）。在此之前，写入会触发 MongoDB 自动新建集合，查询仅返回新建后的写入。MongoDB 以随集合创建的 `owner_ix` 索引作为有效标记——仅删掉 `owner_ix` 也会判定集合已移除（[MongoDB](./mongodb#the-collections)）。原地清空（按查询删除、`TRUNCATE`、`deleteMany`）不属于物理表缺失。
- **`ddl: none` 模式：** 查询同样被拒绝，但节点不写入 `removed`。Elasticsearch/PostgreSQL 上错过表的查询会检查记录；MongoDB 上每次查询都会在主节点检查记录与 `owner_ix`（两次短读）。写入在 Elasticsearch/PostgreSQL 上直接失败，在 MongoDB 上会重建不带 `owner_ix` 的集合。因不持久化 `removed`，节点运行时手工建回空表会导致查询立即返回空数据且不报错——务必停节点后按[在 `ddl: none` 下重新填充](#fill-it-again-under-ddl-none)操作。启动节点前请先建好所有快照表（MongoDB 含 `owner_ix`）；从未有记录的表视作尚未使用，返回空结果。

### 重新填充：提高它的代数 {#fill-it-again-raise-its-generation}

每张快照表记录均含 `generation` 代数（初始为 `1`）。调高代数即可启动新一代回填订阅，它以存储命名，默认存储也不例外（`wow.snapshot:<store>#<aggregate>@<n>`，第 1 代名为 `…#<aggregate>`）。类型或存储回来时 Wow 会自行调高（[新的快照存储](#a-new-snapshot-store)），所以记录可能高于配置项：

1. **删除旧表（或保持删除状态）。** Elasticsearch 请直接删除具体索引 `<name>--1`（不能经别名删除索引，见 [Elasticsearch](./elasticsearch#rebuild)）。保留原表不会自动清空：回填只会用日志中每个聚合的最新版本覆盖旧行，日志未超过或日志中不存在的行会原样残留。若表可能含日志中不存在的数据（例如日志回档或跨环境拷贝），务必先删表。单靠备份恢复快照表也行不通，因为拒绝服务期间节点已跳过了新提交（[备份与恢复](./backup#what-to-back-up)）。
2. **调高代数配置项**至高于错误提示中的值：主快照表用 `wow.aggregates.[<context>.<aggregate>].snapshot.generation`，查询副本用 `.query.snapshot.generation`。配置项默认为 `1`，但记录可能更高：以错误提示中的值为准；若是原地清空的表，则以记录的代数为准，配置项低于它时节点会在启动日志里写出。只调到与记录相同的代数，不会触发填充。
3. **逐个滚动重启节点。** 首个以新代数启动的节点会重新建表并重置记录（清除 `removed`、写入新代数并启动回填，同时保留 `stateRevision` 与重建标记）。回填追平前查询返回 `rebuilding`。
4. **确认完成。** 回填标记追平且无停放聚合（如有请重试或跳过）后，表恢复正常查询；所有节点均切换至新代数后整个流程结束。仍停留在旧代数的节点会打印一次日志列出新旧代数（警告级别；配置项为默认值 `1` 时为信息级别），以记录中的高代数为准。

**运行前提与边界说明：**

- **保持一致的 `wow.snapshot.maintenance-interval`：** 尚未重启的旧节点在下一轮维护读到新记录前会继续跳过条目。为覆盖此窗口，节点首次看到新代数后至少等待两轮维护，再用新日志头校验并标记追平。
- **避开状态修订号原地重建：** 若某节点因执行原地 `stateRevision` 重建（每张表顺序处理最多 `wow.snapshot.rebuild.max-pages` × `wow.snapshot.rebuild.page-size` 个快照）或暂停导致维护轮次拉长，可能在新日志头之后跳过条目，使相关聚合保持陈旧直至下次事件或[按 ID 重建](#snapshots-rebuild-some-on-request)。请待所有 `stateRevision` 重建打印 `The snapshots of <type> in <store> are rebuilt at epoch <e> (state revision <n>).` 后再提高代数（若不慎撞期，重建结束后再提高一次代数即可彻底修复）。
- **安全保证：** 命令加载始终不受影响（缺失或旧快照由日志补全）；调低代数会被忽略并仅记一次日志，不会报错拒绝；续期期间另一节点若撞见缺表，原子条件校验保证不会用 `removed` 覆盖新代数。
- **清理与特殊情况：** 新回填运行期间，上一代回填检查点会出现在启动孤儿告警中。原地清空的表（按查询删除、`TRUNCATE`、`deleteMany`）同样通过提高代数重建（存储无法自动察觉清空）。高代数配置下首次认领表会先以 `1` 认领再续期一次。某一代的回填若已运行过（例如存储连同记录一起被删后留下的），会跳过它用下一代，所以记录最终可能高于配置项。
- **DDL 模式差异：** `ddl: validate` 下续期若发现缺表会拒绝启动，先手工建表再重启；`ddl: none` 下请严格按下方停机顺序执行。

### 在 `ddl: none` 下重新填充 {#fill-it-again-under-ddl-none}

在 `ddl: none` 下，存储不会建表或创建 MongoDB `owner_ix`，也不记录 `removed`；若节点仍在运行时先建出空表，查询会立即返回空结果。切勿逐节点滚动，请严格按以下步骤操作：

1. **停止所有提供该类型查询的节点。** 滞留在旧代数的节点在下一次维护轮次前会直接用空表响应查询且不带 `rebuilding`。
2. **按 `ddl: auto` 结构手工建表：** PostgreSQL 建表及索引，Elasticsearch 在别名后创建 `<name>--1`，MongoDB 建集合及 `owner_ix`。
3. **调高代数配置项**（`snapshot.generation` 或 `query.snapshot.generation`）。
4. **启动节点。** 首个启动节点会重置记录并从日志开头回填，追平前查询返回 `rebuilding`。

节点在拒绝首个查询时会在日志中打印同样的步骤顺序与表名。

## 访问属性 {#access-attributes}

每条已提交事件流、快照与 Sink 记录都会保存聚合当前的访问属性（含属主与空间）。当一次提交改变访问属性时，内置订阅 `wow.access` 会把新属性补盖到该聚合的所有历史流上（Elasticsearch 事件 Sink 同步补盖历史事件文档），确保整段历史始终按当前归属鉴权。不论盖章以什么顺序到达、盖章途中是否又有提交，日志里和 Elasticsearch 事件索引里的每条流，最终都是最新 `(accessVersion, accessEpoch)` 对应的属性。

从 9.x 导入的历史流初始不含访问属性，在补盖之前不会出现在访问策略、属主或空间范围的事件查询中，需由各聚合类型的后台**访问遍历（access walk）**完成补章：

**1. 触发与认领机制**

- **何时运行：** 当类型的日志尚无遍历记录，或记录的是另一套访问模式（声明的属性名、类型、多值性及 `accessRevision`）且旧模式节点已全部下线时，节点自动认领遍历。因此滚动发布新增访问属性后，旧版本最后一个节点停下即自动开始补章。
- **新类型零开销：** 尚无任何流的类型不触发遍历，也不会凭空建表/建集合。首次追加（或启动建查询索引）会直接记为当前模式已完成且零盖章。尚无存储的类型按指数退避探测（1 轮起翻倍至最多 16 轮，默认间隔下约 80 秒）。导入首批流写入后会取代空建表记录并认领遍历，运行中节点则由 `wow.access` 随消费补章。9.x 迁移时，若类型全部实例无失败且（声明了 `@Access` 时）无未读字段，`migrate-data snapshot` 会直接完成历史盖章并标记完成（否则保留遍历未完成交由 V10 节点接手，或在已完成遍历的追赶中告警提示新流留待 `wow.access` 补盖；见[访问属性](../migrate/data#_7-the-access-attributes)）。
- **更新的访问模式一旦开始遍历，就不要再让更旧模式的节点与它的节点同时运行**（日志注册表已记下新模式，或节点记过日志 `The access walk of <type> is claimed for the schema [<schema>]`）。停掉全部新版本节点的完整回滚是允许的：若遍历已开始，旧版本会再次遍历并成为更新版本。若遍历未开始、旧节点仍混跑过、或新版本在旧版本尚存时建出了类型存储，留存节点会记录写明类型的警告、保持 `wow.access.walk.pending = 1`，待另一版本离开后从头重跑——请在归 `0` 前保持其运行（若此前已全部替换，按下文提高 `accessRevision`）。反复上线又崩溃的版本会推迟完成，必须撤下。若在遍历开始前回滚且没有旧节点全程存活，节点不会告警也无未完成遍历：待另一版本离开后，将模式不同的每个类型的 `@AggregateRoot(accessRevision = n)` 提高到未用过的数字并滚动重启节点。（改变模式的普通滚动部署中，旧节点也会按类型记一次该警告——只要新遍历尚未开始，无需操作。）

**2. 执行流程与覆盖副本**

- **盖章前检查点屏障：** 认领后，遍历会等待所有从日志写入该类型历史的订阅（`wow.access` 及 Elasticsearch 事件索引等盖章 Sink）在每个非空分区均推进至遍历 heads 之上，防止晚到条目把旧属性盖回新历史。此后旧节点才提交的流留给 `wow.access`，等 Sink 越过它再盖（见下文**Sink 先追平**）。停放在这些订阅下的聚合不会挡住遍历：重试处理完扣住的条目后，先用聚合当前状态的属性给它的历史再盖一次章，再放开停放。Sink 的重试盖自己的存储；`wow.access` 的重试先盖各 Sink 的存储，再盖日志（仅在有流属性不同时才写日志），因此这样的存储无响应时，停放保持不变。历史无法重放或被存储拒绝盖章的聚合改为停放在 `wow.access.walk` 下，不妨碍被重试停放的放开；跳过停放则什么也不盖。写入订阅落后期间 `wow.access.walk.pending` 为 `1`，日志指出落后订阅与积压量；恢复对应存储或处理停放条目即可自动续跑。
- **分页无锁补章：** 所有写入订阅越过 heads 后，同一时刻由一个节点分页取出聚合（`wow.access.walk-batch`，默认 `100`，每页约 5 秒工作量），用各自短语句依次为每个聚合的历史流盖章——跨聚合不持有锁或连接，任一时刻至多占用日志存储 1 条连接。每页结束后进度持久化在 `wow_log_aggregate`，重启或换节点无缝断点续跑。
- **更新范围：** 访问遍历覆盖事件日志、Elasticsearch 事件索引以及 ClickHouse 当前状态表 `_state`（供数据集读取；历史表 `_state_events` 与 `_events` 保留写入时原值）。快照表则由快照维护独立更新访问属性（状态修订号一致时单次读行直接从状态派生，封口前查询返回 `rebuilding`）。副本补齐前，早期记录缺少新属性键，读该属性的规则（含 `isNull()`）一律按闭失败拒绝（绝不多授权）。
- **每个节点运行同样的 Sink：** 遍历等待运行它的节点上会盖章的 Sink，因此遍历期间各节点须运行相同的 Sink。仅当该 Sink 所写类型没有一个的 `wow.access.walk.pending` 为 `1` 时，才提高其代数（[Elasticsearch](./elasticsearch#rebuild)、[ClickHouse](./clickhouse#rebuild-the-warehouse)）或新增 Sink；无法等待时，停掉所有节点后用新配置一并启动而非滚动重启（若期间混跑过旧模式节点，同时如上提高 `accessRevision`）。

**3. 限流、耗时与调优**

- **自适应节流：** 每处理一个聚合后按 `wow.access.walk-share`（默认 `25%`，如耗时 3 ms 则休眠 9 ms）控速，且每秒上限不超过 `wow.access.walk-rate`（默认 `500` 个聚合）。每秒通过自适应查询上限检测日志写入压力（等待连接或追加延迟升高）：受压时份额逐次减半最低至 1/8，压力解除后每秒恢复 1/8。读取历史共享日志存储查询隔板，被隔板拒绝计作受压并于 1 秒后重试。（配置了固定 `query.max-concurrent` 的存储无压力信号，维持原份额。）
- **实测吞吐（4 核基准环境，200 cmd/s，每聚合 10 条流）：** 默认份额下 PostgreSQL 约 150 聚合/秒、MongoDB 约 40 聚合/秒——10 万聚合分别约需 11 分钟与 40 分钟，1000 万聚合约需 19 小时与 3 天（持续写压下最慢降至 1/8）。这些数字测于新增每页后新提交核查之前，现在每个聚合还包含该次按键读取，整体遍历会稍慢一些。
- **维护窗口提速：** 低峰期可将 `wow.access.walk-share` 调高至 `1`（结束后务必调回）。同基准下 PostgreSQL 全速遍历时命令 p99 延迟仍在噪声范围内（主要消耗 CPU）；MongoDB 全速遍历则会使命令中位延迟约翻倍，若遍历期间（`wow.access.walk.pending == 1`）命令延迟上升请果断调低。
- **MongoDB 新增属性提醒：** 在 MongoDB 上新增访问属性后，每个聚合的首次新提交都会触发 `wow.access` 不受 `walk-share` 限制地回溯盖章（最坏基准中每条命令都命中未盖章聚合，中位延迟升至约 7 倍），请避开业务高峰发布。

**4. 异常聚合与监控估算**

- **损坏聚合单条停放：** 历史无法重放或因自身数据被存储拒绝盖章的聚合会停放在 `wow.access.walk` 下，记一次日志并计入 `wow.maintenance.skipped`（`kind = access-walk`），其余聚合照常完成（存储宕机/过载则暂停并从游标续跑）。停放聚合保留原属性（对新增属性闭失败）；发版修复后重试条目即可补章解决，跳过则直接解决且不补章。
- **核心指标与剩余时间估算：**
  - `wow.access.walk.pending`：当前节点访问模式遍历完成前为 `1`（混跑他模式期间同样为 `1`；无遍历时不报）。
  - `wow.access.walk.walked`：日志注册表中当前模式已盖章聚合总数（同模式节点报值一致；日志记录他模式时为 `0`）。
  - `wow.access.walked` / `wow.access.stamped`：本节点已遍历聚合数与按原因分类的已盖章流数（[指标](../reference/observability#metrics)）。
  - **估算剩余耗时：** 先查聚合总数——对快照做 `count` 查询（`{ "kind": "count", "filter": { "op": "match-all" } }`，[查询](../data/querying)）或直查日志（PostgreSQL：`SELECT count(*) FROM wow_log__<context>__<aggregate> WHERE version = 1`；MongoDB：`countDocuments({ version: 1 })`），减去 `wow.access.walk.walked`，再除以各节点 `rate(wow_access_walked_total[5m])` 之和。
  - **查看注册表详情：** PostgreSQL 查询 `SELECT context, aggregate, access_walk FROM wow_log_aggregate`；MongoDB 查看 `wow_log_aggregate` 文档的 `access_walk` 字段。完成时记录日志 `The access walk of <type> is completed: <n> aggregates stamped.`

**修改属性派生公式后：** 若只改了派生逻辑而未改变属性名、类型或多值性，访问模式保持不变，不会自动触发遍历，历史将继续保留旧值直至各聚合再次提交（事件查询、快照查询与数据集比对存储值，而强一致单点状态读始终按当前模型派生：快照与模型相符时用快照，否则用从日志重放的状态，最多重放 `wow.query.state.max-replay` 条流，绝不沿用快照存储的属性：[读取状态](../guide/reading-state#who-sees-a-state)）。要让全量历史按新公式重盖，请提高 `@AggregateRoot(accessRevision = n)`（[声明访问属性](../guide/ownership#declare-access-attributes)），注册表模式会带上 `;revision=n`（如 `department:string;revision=2`），待旧节点下线后自动遍历事件流、快照、Elasticsearch 事件索引与 ClickHouse `_state`（回滚也会再遍历一次）。

**当属性由新增的事件字段派生时：** 在同一版本中提高 `accessRevision`。旧版本节点计算聚合状态时缺少该字段，因此既不在它提交的流上写入属性，也不给历史盖章，并对每个聚合类型打印一条警告；在认识该字段的节点盖章之前，访问策略下的事件查询不会返回这些流（[升级部署](./upgrades#your-code-access-attributes)）。无论属性是否由该字段派生，在此期间都不会被当作已处理：

- **`wow.access` 停放该聚合：** 在这样的节点上需要给它盖章时，重试用尽即停放。在此之前，更早的流保留原属性，被这次提交撤销权限的读者仍能看到它们。停放条目会自动重试，待认识该字段的节点接管分区后即补齐历史；若自动重试已用尽，请在升级后手动重试。出于同样原因，会盖章的 Sink 自身停放的聚合在此类节点上重试时也保持停放，而不会在历史文档仍带旧属性时直接解除停放。
- **访问遍历不给该聚合盖章，但会为本节点能完整计算的其余聚合盖章**，遍历保持未完成（`wow.access.walk.pending = 1`），游标留在含该聚合的页之前。节点先把遍历让出 1 分钟，由认识该字段的节点从游标处继续并完成遍历。若没有这样的节点接手，它就自己为其余各页盖章，需要多少轮就跑多少轮，且不移动游标。盖完之后它不再接手这次遍历，只在 2、4、8 分钟后以及此后每 15 分钟重复一次写明该聚合的日志（节点重启后从头再来）。认识该字段的节点随时可以接手。回滚后其余聚合仍能完成盖章；对遗留的聚合，请在 `@JsonIgnoreProperties` 中列出该字段，或重新升级。

**Sink 先追平：** `wow.access` 补章时（流由更早的访问模式提交，或不带属性），先等写入该类型历史的每个 Sink（Elasticsearch 事件索引、ClickHouse `_state` 表）的检查点都越过这条流，在此之前什么也不盖；然后盖到它们都已越过的最后一条流为止，先盖 Sink 的存储，最后盖日志；更晚的流在轮到它自己的条目时再盖。重试、访问遍历与运维对 `wow.access.walk` 条目的重试，同样不会把日志盖到 Sink 尚未越过的流。Sink 通常在一两秒内越过，落在 `wow.access` 的重试之内；若一直落后，该聚合会停放在 `wow.access` 下，与其他停放条目一样重试。在此之前，日志与 Sink 的存储都保留尚未盖章的流的原属性。没有任何待办只存在内存里：节点在任何一步停止或崩溃，都会把这条条目留给分区的下一任属主，从头再做。

## 数仓 {#the-warehouse}

ClickHouse Sink 同样是日志订阅：其表由事件日志派生，重复投递时依然保持数据精确（[ClickHouse](./clickhouse#delivered-once-read-once)）。

若 ClickHouse 表不符合 Sink 预期结构（缺少格式注释、列定义不同或缺少计算列），Sink 写入会失败并指明表名（[schema 管理](./clickhouse#schema-management)）。数仓中不含日志之外的事实数据，直接删除不匹配的表并调高 Sink 代数，新一代订阅即可从日志重新填满（[重建数仓](./clickhouse#rebuild-the-warehouse)）。

## 保留日志的全量派生存储重建 {#log-preserving-full-derived-store-rebuild}

当集群需要干净重建全部派生读存储——快照（MongoDB、PostgreSQL 或 Elasticsearch）、Elasticsearch 事件检索索引与 ClickHouse 数仓表——同时绝不丢失领域历史、也不触发 Saga 与 Reactor 重放时，保持主库中的事实表不动，全部通过**调高代数（generation）**驱动重建：

| 存储 / 数据 | 保留或重置 | 操作方式 |
| --- | --- | --- |
| 事件日志（`wow_log__*`、`wow_log_partition__<context>`、`wow_log_aggregate`、`wow_format`）、唯一键预留、创建认领、定时器、失败台账（`wow_failure_ledger`）、快照表登记表（`wow_snapshot_table`、`[<prefix>_]wow_snapshot_table`） | **保留** | 严禁删除、清空或手工改行；事件日志是唯一事实来源，`wow_snapshot_table` 记录各快照代数 |
| `wow_checkpoint` 中的 Saga、Reactor 与自定义处理器检查点 | **保留** | 保持原样，避免 Saga 与 Reactor 重复发出历史命令或副作用 |
| 主快照与查询副本快照表/集合/索引（`wow_snapshot__*`） | **重置并回填** | 仅删除按聚合划分的快照表/集合（MongoDB 须先停节点）或具体索引 `<name>--1`，并调高 `snapshot.generation` / `query.snapshot.generation` |
| Elasticsearch 事件索引（`[<prefix>_]wow_events__*`） | **重置并回填** | 删除具体索引 `<name>--1`，并调高 `wow.stores.<name>.sink.generation` |
| ClickHouse Sink 表与视图（`_state_events`、`_state`、`_events`、`_state_mv`、`_events_mv`、`_state_flat`） | **重置并回填** | 删除派生 Sink 表与视图（保留 `wow_catalog` 与自定义视图所在独立库），并调高 `wow.clickhouse.sink.generation` |
| 状态视图缓存（Redis `wow-cocache`） | **清理（如启用）** | 启动节点前清理对应缓存键（[恢复数据库后](../guide/extensions/cocache#after-a-restore)） |

> [!WARNING]
> **切勿为触发派生存储重建而手工删除 `wow_checkpoint` 或 `wow_failure_ledger` 中的行。** 手工删检查点可能导致 Saga/Reactor 重放或丢失扣住的停放条目。调高快照与 Sink 代数会以全新订阅（`wow.snapshot:<store>#<aggregate>@<n>`、`wow.elasticsearch-sink@<n>.<aggregate>`、`wow.clickhouse-sink@<n>.<aggregate>`）从序号 `0` 开始回填，同时保持 Saga 与 Reactor 检查点毫发无损。

按以下顺序逐服务执行：

1. **先等待后台迁移静默（必要时停服）：** 确认当前无进行中的 `stateRevision` 重建（已打印 `The snapshots of <type> in <store> are rebuilt at epoch <e> (state revision <n>).`），且待重建 Sink 所写各聚合类型的 `wow.access.walk.pending` 均为 `0`。满足以下任一条件时，务必在第 2 步前**停止该服务的全部节点**：
   - 任一待重建快照存储运行在 **MongoDB** 上（在节点运行时删除任何 Wow MongoDB 集合在任意 `wow.ddl` 下均不受支持且不安全：写入会静默重建缺少 `owner_ix` 与查询索引的集合，导致下次维护检查前查询残缺，见 [MongoDB](./mongodb#the-collections)）；
   - 任一待重建存储运行在 **`ddl: none`** 下；或
   - 无法等待进行中的访问遍历结束。
2. **仅清理派生存储（保持 `wow_log__*`、`wow_snapshot_table`、`wow_checkpoint` 与 `wow_failure_ledger` 不动）：**
   - **快照：** 删除按聚合划分的快照表/集合（`wow_snapshot__*`，切勿删除 `wow_snapshot_table`）或删除 Elasticsearch 具体索引 `<name>--1`。`ddl: validate` 或 `ddl: none` 下需预先手工建好替换的空表/集合（MongoDB 含 `owner_ix`）或 Elasticsearch 的 `<name>--1` 及写别名。
   - **Elasticsearch 事件索引：** 删除具体索引 `[<prefix>_]wow_events__*--1`。`ddl: validate` 或 `ddl: none` 下预先建好替换的空 `<name>--1` 索引及其写别名 `<name>`。
   - **ClickHouse 数仓：** 删除聚合 Sink 表与视图（集群部署含各分片 `_local` 表；除非重建共享该库的全部服务，否则保留 `wow_catalog`）。`ddl: validate` 或 `ddl: none` 下在启动节点前预先建好替换的空表与视图。
   - **Redis 状态视图缓存（`wow-cocache`）：** 若状态结构有变或存在旧缓存，清理对应聚合类型的缓存键。
3. **调高每个派生存储的代数**至高于历史上运行过的最高代数（若此前调高过，可查看启动日志或 `GET /wow/ops/subscriptions` 中的 `orphans`）：
   - 主快照：`wow.aggregates.[<context>.<aggregate>].snapshot.generation`（默认 `1` → `2`+）
   - 查询副本快照：`wow.aggregates.[<context>.<aggregate>].query.snapshot.generation`（默认 `1` → `2`+）
   - Elasticsearch 事件 Sink：`wow.stores.<name>.sink.generation`（默认 `1` → `2`+），并将所有 `wow.subscriptions.[…wow.elasticsearch-sink…]` 覆盖项改名为 `wow.elasticsearch-sink@<new>.<aggregate>`
   - ClickHouse Sink：`wow.clickhouse.sink.generation`（默认 `2` → `3`+），并将所有 `wow.subscriptions.[…wow.clickhouse-sink…]` 覆盖项改名为 `wow.clickhouse-sink@<new>.<aggregate>`
4. **滚动重启节点**（若第 1 步已停服则统一启动）。新一代订阅会从保留的事件日志开头回填全部派生存储，期间命令照常提交，Saga 与 Reactor 停留在既有检查点上；Sink 启动时会自动刷新其 `wow_catalog` 元数据行。
5. **验收追平与清理旧代孤儿：**
   - 确认 `GET /wow/ops/subscriptions` 中每个新一代回填与 Sink 订阅的所有分区 `lag` 均为 `0` 且订阅的 `parked` 为 `0`（同时确认指标 `wow.subscription.backlog == 0`、`wow.subscription.progress == 1`）。
   - 确认快照、事件与数据集查询均由 `Wow-Freshness: rebuilding` / `behind` 恢复为 `Wow-Freshness: current`。
   - 在 Ops 控制台中跳过 `orphans` 所列、归属于已清空旧代的遗留停放条目（[改名与回卷](./ops-console#rename-and-rewind)）。
   - 若分析目录监视的 ClickHouse 表在重建后存在列类型变化，确认或重新发布受影响的数据集（[重建数仓](./clickhouse#rebuild-the-warehouse)）。

## 停放的聚合 {#parked-aggregates}

被故障订阅停放的聚合不会丢失数据：恢复重试时，订阅会从停放时的精确版本重新读取该聚合事件流，处理函数按顺序接收所有错过的事件（[失败与重试](../guide/failures#parked-aggregates)）。
