# 04 抄到别处：Sink

接着[订阅](04-subscriptions.md)写：把日志里的事实抄到 Kafka、ClickHouse、Elasticsearch 与 CoCache 的内置订阅（§4），以及发布流与外部目标的边界。订阅怎么跑、失败与起点（§1～§3）在[订阅](04-subscriptions.md)，上下文之间与等待（§5～§6）在[上下文之间与等待](04-contexts-and-waits.md)。

## 4. 抄到别处：Sink

Sink 是内置订阅，只管写；写成才推检查点，重写按 `ref@version` 去重。`PreparableSink`（ClickHouse、ES）须 `prepare()` 成功才取条目与存 >0 检查点，失败停分区重试；启动前问 `startupRefusal()`，确知目标有误拒启，读不到只警告。检查点 >0 后目标被删不重建，以 `SinkDestinationRemovedException` 停分区、查询答 409，直至调高 `sink.generation`。

| Sink | 写什么 |
|---|---|
| Kafka，`wow.transport-sink.<聚合>` | 发布的流，给别的上下文与外部系统（[§5](04-contexts-and-waits.md)）：事件先升到当前修订号，敏感值先遮罩（[10](10-data-access.md)） |
| ClickHouse，`wow.clickhouse-sink@2.<聚合>` | 数仓与数据集的源；各表见 [08](08-clickhouse-tables.md) |
| Elasticsearch，`wow.elasticsearch-sink.<聚合>` | 事件流的副本，供全文检索；从不存日志 |
| CoCache，`wow.cocache-sink.<聚合>` | 最新状态的缓存，供别的服务按 ID 读，先遮罩；属主在缓存里报敏感指纹（租约 30 秒），遮法不同的版本并存时只驱逐不写 |

哪些 Sink 收到原值、何时遮罩，见[敏感值与个人数据](10-data-access.md#敏感值与个人数据)。

待写的记录限内存：节点的 Sink 平分堆的一成，满了先等再读状态，不占处理超时。守 `SinkHeldBytesTest`。

历史盖章只守一条：各 Sink 的检查点都越过的流，日志里才抬到认领的纪元，更晚的等自己的条目。目标没盖完，条目、停放或遍历游标不动，崩了由接手的重来。等不到，或本节点少读了字段，就重试、停放，不当盖过：否则被撤销的人还看得见旧历史。守 `AccessRuleRInterleavingTest` `PartialStateAccessStampingTest`。

### 发布的流里，每个提交都有一条记录

事件全部退役的提交也发，只是记录里没有事件；只改定时的照样发。同一聚合的版本因此连续，接收方看到跳号就知道缺了，停放在缺的那一版（见过哪一版只记在内存里，见[例外](exceptions.md) 1）。只有发往主题的 Sink 这样，数仓与索引的读者不跟版本，不写空记录。

- 没取：不发没有事件的提交：接收方分不清是缺了还是本来就没有；在记录里写上一版的版本号：Sink 要按聚合记住上次发到哪里，热路径上多一份存储
- 守住：`PublishedSinksTest` `TopicVersionGapTest`
- 来历：D482、D491、#6786

### 能证明遮罩什么都不改的，不解析就写出

`CodecConformance` 拿模式比对序列化器，经 `CodecConformingMasks` 答某个类写出的 JSON 是否一定不被遮罩改动。`SharedStates` 记着来源：只有本节点编解码器写的状态、本节点提交或刚升级的事件走这条路，导入的与从日志读回的照常解析、遮罩。快路径的门槛：删掉后每次操作的分配或 CPU 多出 5% 以上才留。

- 没取：每条都解析再遮罩。连同 [`LogJsonScanner`](03-stores.md) 等快路径一起删，GCP C3D 上 `component-pg@100k` 分配多 9.3%～27.0%，`e1-pg-uniform@100k` CPU 多 9.1%、分配多 5.9%，`e3-pg@100k` 分配多 9.4%（`bench.yml` 52888211894）
- 守住：`CodecConformanceTest` `SinkMaskFastPathTest`
- 来历：#7827、#10570

### 写到的地方比日志活得久：它自己写明最后来自哪次提交

日志回滚后，状态视图缓存仍答丢失历史并拒新提交。每分区存最后提交标记：先于状态写、不退回、不过期、同前缀。启动前核对日志（`MarkingSink`），缺失拒启；读不到不挡启动，断连逐分区轮询；查出丢失单记错误并停该分区。

- 没取：写入被拒时再比较，只查得出又有提交的聚合；每个类型一个条目，慢的分区会用旧提交盖掉新的
- 守住：`SinkHistoryTest` `SinkOutageTest` `LostHistoryTest` `StateViewMarksTest`
