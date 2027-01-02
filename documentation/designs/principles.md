# Wow 准则

定稿：2026-12-22。

拿一份代码、它的检查结果和上个正式版，就能判对错的要求。它在[宪法](constitution.md)之下，在其他一切文档与代码之上；与宪法不符，改的是准则。意思要改，连同“解”，由所有者定；“守”与“缺”随代码在同一个 PR 里改。

- 〔〕是它守的那句宪法，做不到这条，那句就落空。只定结果，不定做法。
- **守**：违反时会红的测试；重名的写上模块。**解**：宪法有两种读法时取哪一种。写明了上限、会自己追上的短暂延迟（秒级），不算落后，也不算两个入口不一致；上限写在文档里。
- **缺**：待建的检查。标 ▲ 的 10.0.0 前补上，只限丢数据、越权、算错、冻结的格式，以及今天已经违反的；其余 10.1.0 前补上。
- 守不住的见 [exceptions.md](exceptions.md)。

## 对用户的承诺

守宪法的目标与三条价值。价值说用户得到什么，这里说做到什么才算数。

**写**

- 〔至多变一次〕同一请求 ID 对同一目标只提交一次。守 `EventLogSpec` `KernelClusterTest` `CreationRetryTest`。
  解：重试是原样再发，没给聚合 ID 的创建也得到同一个聚合。同一个请求 ID 换到别的聚合上是误用：认得出就不提交，看得到原来那个聚合的答“请求 ID 已被用过”，看不到的答“不存在”；MongoDB 只在同一分区内认得出，文档写明。

**传**

- 〔至少一次〕订阅该收的条目，没处理完、没停放、broker 也没确认的，检查点不越过它；没订的、用户明说略过的、重复导入的，以及目标表已标为被删的内置订阅，不算该收。读日志不越过还可能提交的位置。守 `SubscriptionCheckpointTest` `SubscriptionParkingTest` `HeldEntriesTest` `PublishedSinksTest` `EventLogSpec`。
- 〔按先后〕前一版没处理完，不处理同一聚合的后一版；前一版停放了，后面的都扣住，直到它处理好，或由人明说略过。换节点、加分区、重试时也一样。守 `SubscriptionOrderingTest` `SubscriptionParkingTest` `RetryStartTest` `TopicGrowthOrderTest`。缺 真实存储上杀节点时的先后。
- 〔请求 ID 不变〕同一订阅重投同一条提交，每条引出的命令都得到原来的请求 ID，不同的命令不会撞；处理函数里的先后、类改名、别的事件退役、Wow 升级都不改变它。守 `DerivedIdentityTest` `DerivedRequestIdsGoldenTest` `RedeliveredAfterEvolutionTest` `SinkStoredPositionsTest` `SagaReceiptsTest`。
  解：订阅换了名字从头读，是新订阅，不是重投。

**用**

- 〔同一份领域模型〕路由、文档、客户端、查询描述、视图与仪表盘都取自 Manifest，没有第二处手写。守 `OpenApiRouteTest` `manifestDocuments.test.ts` `defineView.test.ts`。缺 视图测试用编译出的描述符。
- 〔同一份领域模型〕同一条规则只实现一处；不得不在几处各实现一遍的（各数据库、客户端与服务端、构建检查与序列化、Kotlin 与 TypeScript），由一套共同的对照测试守住。错误码、指标名与配置键各只定义一次。守 `QueryBackendSpec` `StoreTck` `WrittenSchemaParityTest` `CodecConformanceTest` `wowConformance.test.ts` `FrameworkErrorTableTest` `MetricNamesTest` `ConfigurationReadersTest`。缺 各数据库的对照用例由能力描述生成，不靠手写。
- 〔说过的不用再写〕类型、可空、枚举、说明与隔离列，不写就取自模型，写得矛盾就拒绝。见例外 3。
  解：写在说明注解里的才算说过，枚举构造参数里的中文名不算；视图给列另起显示名，不算矛盾。

**能上线**

- 〔能上线的系统〕文档写了的能力，照文档起的服务里就用得到。缺 每项公开的能力至少有一例，从起好的宿主走到结果，不用假服务器，也不手工拼内部对象。

## 第一条　事实

- 〔不得丢失〕写入落盘或到达多数副本，才答“已提交”；说不准就答“结果不明”。内存存储只供开发与测试，不在此列。守 `MongoWriteConcernTest` `MongoFailoverTest`（每晚）`MongoVersionKeyHolderTest` `PostgresFailoverTest` `KernelBatchSettlementTest` `KernelFailedRetryTest` `PostgresSynchronousCommitTest` `KernelThrownAppendTest` `StoreTck`。
- 〔只能追加〕没有代码改写或删除日志行，只有“现在谁能看”一栏除外。守 `EventLogAccessCases` `PostgresEventLogAppendOnlyTest` `MongoEventLogAppendOnlyTest`。
  解：这一栏由事实算出，供授权用；提交时记下的归属才是事实。
- 〔谁、何时、因何〕命令不论从哪来，提交里都有这三样，操作人是认定的那个。守 `KernelTest` `CommandGatewayTest` `CommandOriginAuditParityTest`。

## 第二条　状态

- 〔重算必须相同〕演化函数只看原来的状态、事件和它所在的提交，计算属性只看状态；都不看时钟、随机数、默认时区与语言。守 `ReplayCheckSpecTest` `DetektPurityFunctionalTest`。
- 〔从事实重算〕只有演化函数能改状态；决定函数改了它，测试里必定失败。守 `DecidePuritySpecTest`。
  解：直接改状态是业务代码写错，由聚合的测试守住；运行中不查，文档写明。
- 〔与原来相同〕写成 JSON 再读回来的状态与事件，能赋值的成员都与内存里的相等；JSON 留不住的，构建时拒绝。守 `StateRoundTripProbeTest` `UnheldStateMembersTest` `EventReplayRetentionTest`。缺 类型写成任意的，构建时告警。
  解：只留一部分的平台类型（如 `ZonedDateTime` 只留偏移）与类型写成任意的（读回来是键值、文本或数），文档逐个写明，不算违反。

## 第三条　一致

- 〔只改一个聚合〕没有让调用方把几个聚合绑成同成同败的入口。日志成组写入只为省往返：一条被拒，别的照样提交；一起断了线的，各自答“结果不明”。守 `KernelBatchTest` `EventLogBatchCases` `DefaultAppendAllTest`。缺 合同测试里，成组写入与逐条写入的答复相同。
  解：决定途中调用别的聚合，是另一个命令，各自提交。
- 〔最新的状态〕凭缓存或快照作出的提交、拒绝与“没有变化”，都经日志确认没有更新的版本。守 `KernelStateCacheTest` `KernelClusterTest`。缺 模拟里也判“没有变化”。
  解：成组决定可以依据前一条刚算出的状态；前一条没写成，后面的重来。
- 〔最新的状态〕所依赖的唯一约束不在，就一条也写不进去，并点名缺哪个：`auto` 与 `validate` 在启动时拒绝，`none` 最迟在第一次写时拒绝。核对约束本身，不只核对名字。守 `PostgresKeysValidateTest` `PostgresNoneKeysTest` `MongoStoreDdlTest` `MongoNoneKeysTest`。
  解：节点运行时有人把表删掉，属于绕过 Wow 改数据，在前提之外。
- 〔一次提交全部事件〕一个命令的事件与它设的定时，要么全部提交，要么一个也没有；读的人看不到一半。守 `EventLogBatchCases` `EventLogFaultContractTest`。

## 第四条　身份

- 〔共同确定〕四样有一样不同，在存储、主题、缓存与读模型里就是两个键，拼成文本或表名也不撞。守 `SnapshotStoreSpec` `ModelRegistryStorageClashTest` `SinkSpec`。
  解：放不下而改用 SHA-256 一类的摘要，算不撞。
- 〔不得改变〕算分区的办法不变。聚合、上下文改名却没留旧名，构建时拒绝；日志里有而模型不认识的类型，启动时点名报出，健康检查一直看得见。固定租户与数据不符的，拒绝启动。守 `PartitionerTest` `StoredHistoryGateTest` `UnmodelledLogTypesTest`。

## 第五条　隔离

- 〔由授权定〕公开端口上的命令、读取与自定义路由，各由谁授权，服务要说明：本服务的授权器、本服务入口上的 CoSec、网关，或对所有人开放。只管运维命令的授权器不算说过。缺一样就拒绝启动，开发配置除外。`wow.cosec.mode: gateway`，或 CoSec 已在本服务入口上裁决，三样都算说过。守 `OperationalAuthorizationTest` `HostPublicPortAuthorizationTest`。
  解：内部端口由网络策略守（宪法的前提），调用名单是另加的防护，不列不算违反。
- 〔认定的为准〕身份与应用名来自宿主配置的解析器，来源地址来自连接或宿主信任的代理；请求自己写的一律不信。生产环境没说身份从哪来，就拒绝启动。守 `HostCallerResolverRequiredTest` `PublicRouteParametersTest` `RequestFactsRoutesTest`。
  解：开发配置信任请求头里的身份，是宿主选的，只在写明的开发配置里成立。
- 〔明确允许〕能碰整个租户的调用方，由解析器明说；没说又没有所有者的，碰不到归个人所有的已有数据。服务用自己的身份行事就是明说；替用户转发的，仍按那个用户判。守 `EntryMatrixTest` `ReadMatrixTest`。
- 〔能碰谁的数据〕命令、状态、历史、事件、查询、汇总、流、数据集与运维，对同一调用方是同一条边界。守 `EntryMatrixTest` `ReadMatrixTest` `AccessFilterSpec` `DatasetAccessSpec` `PublicRouteIsolationSweepTest` `OperatorMatrixTest`。
- 〔判断不了，必须拒绝〕解析器、授权器或访问策略抛错、超时、说不清时，不当作允许，也不当作匿名：当场能答复的拒绝；已受理的命令留着再判，判不了就停放。守 `RelayedAuthorizationTest` `ProblemMapperRoutesTest` `KernelAccessPolicyTest` `AuthorizationParityTest` `DeciderFailureMatrixTest`。
- 〔必须看不到〕调用方无权看到的，答复与不存在时一样：状态码、错误码、正文与响应头都分不出，原因只进审计。日志、指标与框架自己写的错误文字里，除聚合的身份外不出现业务值。守 `StateVisibilityRoutesTest` `KernelAccessPolicyTest` `CommandBodyTextTest` `InvisibilityResponseParityTest` `CanaryValueRedactionTest`。
  解：看得到但改不了的、动作未获授权的，照实答“不允许”；创建也是。因为要重放太多、历史断档或算不出访问属性而判不出的，可以照实答，露出的只是编号存在。领域写给调用方的拒绝理由（决定函数里 `require` 的文字也是）照原样给，也会进台账，所以不得写敏感值；业务代码抛出的异常原文只进节点日志，不出服务。

## 第六条　重建

- 〔从事实重建〕快照、事件索引、数仓、投影与状态缓存，删掉后都能从日志重填，重填的结果以日志为准。守 `SnapshotRebuildSpec` `ClickHouseSinkGenerationTest` `ElasticsearchSinkGenerationTest` `PostgresSnapshotTableRemovedTest`。缺 投影也跑“删掉、重填”；索引与数仓重填后比对内容。
  解：读别的上下文的，日志就是主题里还留着的那些；要追得更久，由发布方把保留期设长。
- 〔必须能重建〕重建时命令照常提交，默认的等待照常返回。守 `SnapshotRebuildSpec`。
  解：把一个类型自己的快照换到从没用过的存储，分两步：先当副本填完，再切过去；默认的等待照常返回，说的是这样换。
- 〔读模型〕重建、恢复、升级与再次导入 9.x 历史，都不让 Saga 与反应器重做旧事；认不出它们读到哪里，就拒绝启动。守 `ImportedHistoryTest` `UnadoptedCheckpointsTest` `ProcessorBindingTest` `RenamedServiceTest` `SnapshotRebuildSpec`。
  解：新加的默认不读以前的历史（服务第一次接入别的上下文除外）；用户写明从头，就从头。

## 第七条　失败

- 〔能查、能处理〕失败都落在答复、台账、健康检查或指标里，只有日志不算；要人处理的，必须落在台账或健康检查。撤销动作的失败、“已受理”之后的失败也一样。守 `FailureLedgerSpec` `SubscriptionParkingTest` `SnapshotRewriteSkipsTest` `OpenApiAgreementTest` `LogOnlyCatchRulesTest`。
  解：“已受理”不等于落盘，节点断电会丢，这一级的含义里写明；节点没断电的失败，照样要留下。
- 〔必须弃用〕存下的数据，核对过属于日志现在这段历史才用；对不上的不用，在健康检查或指标里报出是哪个存储、哪个类型，并自动重写，重写好才再用。日志恢复到旧备份后，比它新的快照、检查点、索引、数仓与缓存都是对不上。守 `StaleSnapshotVerificationTest` `StaleSnapshotStateReadsTest` `StaleSnapshotRefreshesTest` `StaleSnapshotRejectionReportingTest` `SnapshotRetractRebuildTest` `SnapshotAuditTest` `CheckpointPastTheLogTest` `LostHistoryTest` `SinkHistoryTest` `RestoredSnapshotStoreTest` `PostgresRestoredLogHostTest` `MongoRestoredLogHostTest`。见例外 5。
  解：模型改了、还没重写到的快照是落后，不是对不上：命令不用它，查询可以用，但要标明。分不清哪些受影响，可以不启动。启动审计完之前快照查询标 unknown，已知对不上的行修复期间可标 rebuilding 并继续回答。
- 〔不得当作没有〕历史断档时，命令、读取、订阅与导出都停在断档处，答“历史不完整”。守 `BrokenHistoryTest` `StateLostHistoryRoutesTest` `PostgresTailReadsTest` `TopicVersionGapTest` `KafkaTransportUnitTest` `TopicBeginningsTest` `TopicBeginningsWaitTest` `EventStreamExporterTest` `EventLogSpec`。见例外 1。
  解：分区里缺一个序号，不知道属于谁，停住整个分区不算拖住别的聚合。从头读主题的，还留着的最早一条就是起点，不算断档，每个分区报一次；读过以后，没读到的被清掉了才是断档，用户写明才可越过。主题被人删掉又重建的，按新主题从头读，并报出。
- 〔不得拖住〕处理函数超时或抛错，只停放它自己的聚合；同一条在原地连试，占位总共不超过一个上限（默认 5 分钟，到时正在跑的那次跑完为止），到了就停放，以后再试。停分区只为公共故障；凭几个聚合一起失败推断出来的停顿必须有上限，到了就各自停放。守 `InferredPauseBoundTest` `InPlaceBudgetTest` `SubscriptionOrderingTest`。见例外 2。
  解：不理会取消的处理函数停不下来，不支持：健康检查报停住，要改代码并重启。
- 〔构建或启动时拒绝〕不认识的键、不可能的值、确定不起作用的设置，模型里绑不上、存不下、查不了的写法，都点名拒绝；滚动升级中正常会出现的，以及节点自己判不准的，只告警并点名；可能读错已存数据的（如没验证过的 Jackson 版本）照样拒绝。守 `ConfigurationKeysTest` `DocumentedKeysGuardTest` `InertSettingsTest` `ShapeMatrixTest` `ManifestCheckTest` `StoreTck`。缺 文本、枚举与组合里不可能的值。

## 第八条　诚实

- 〔不确定〕请求可能已送出、又没等到确定答复的，转发、HTTP、事件流、两种客户端与界面都答“结果不明”，不说成失败，也不说成没送出；带着原请求 ID，再发时用它。界面可以只让人先核对，不给再发。守 `UnansweredRequestsTest` `settledCommands.test.ts` `HttpCommandStreamEventsTest` `commandBounds.test.ts` `actionRunner.test.tsx`。
- 〔近似或不全〕截断、近似与只数到上限，答复或描述符里有字段写明，进程内调用与界面也一样；只写在文档里不算。守 `SnapshotRecordCases` `QueryModelDescriptionTest` `RoundingContractTest` `DescriptorRoundingAndOverflowTest` `resultIssues.test.tsx` `chartHonesty.test.tsx` `BackendNumbersReferenceTest`。
  解：调用方要前 N 组，得到 N 组不算不全；系统替他截的才要标。
- 〔判得出〕算不出的，不答成空、零或不存在，也不悄悄漏算：已有提交而表没建，或表被删，就拒绝或标明，一条提交也没有的答空就是对的；没有记录可算的合计与平均答 null，算明说；策略要隐去的小计数，按实际命中判，不按调用方要数几条。守 `PostgresSnapshotTableRemovedTest` `RemovedSinkDestinationTest` `DatasetMinimumGroupTest` `SnapshotAggregationCases` `ClickHouseColdStartProvisionalTest` `DatasetColdStartRebuildingRoutesTest`。
- 〔落后〕查询、视图与仪表盘落后时看得出来，不拿读取时间冒充数据的时间；说不出的（如外来数据）写明不知道，重建中的写明在重建。守 `SnapshotRebuildRoutesTest` `HostReadFreshnessTest` `HostReadFreshnessEdgeCasesTest` `ReadFreshnessRoutesTest` `QueryFreshnessContractTest` `freshness.test.tsx`。

## 第九条　接续

- 〔自动接手〕一个节点停了，它在做的读日志、读主题与发定时，都有别的节点接着做；没有只能由一个节点做的事。被接手的节点若还在提交命令或发定时，也只依据最新的版本提交，同一请求 ID 不多变一次。守 `ClusterTest` `FatalNodeTest` `ScheduledCommandsTest`。缺 逐个循环写明由谁接手；杀掉握着定时的节点。
  解：停不下来的处理函数可能重做同一条，属于至少一次。
- 〔看得出来〕循环停了或每轮都失败、订阅落后、分区没人管、到期的定时没发出（用户设了过期作废的除外），健康检查或指标都点得出是哪一个。守 `NodeLivenessTest` `NodeSubscriptionHealthTest` `NodeHealthTest` `FailingLoopsTest` `ReadFreshnessSamplerResilienceTest` `SwallowerRulesTest`。

## 第十条　演进

- 〔格式必须公开〕日志的每一栏与消息信封都写在公开页面上，与测试比对的样本一致。守 `ProtocolSamplesTest` `docs-samples.test.mjs` `live-samples.test.mjs`。
- 〔一直读得懂〕每个 x.Y.0 写下的样本各存一份，只增不改；以后同一主版本的每一版都读出同样的记录、算出同样的状态；下个主版本换了格式的，由迁移工具完整搬过来。守 `EventUpgradeTest` `PostgresFrozenShapeGuardTest` `MongoFrozenShapeGuardTest` `FrozenWireSamplesTest` `PostgresFrozenSamplesTest` `MongoFrozenSamplesTest` `ElasticsearchFrozenSamplesTest` `pr-safety.test.mjs`。
- 〔要略过哪些，只能由用户明说〕用户改自己的模型，旧事件照样读得全：改完读不出旧值、或读出来会变的（删字段、改名、收窄类型），没有新修订号和升级函数，也没点名略过的，构建时拒绝，已经记进基线的也算；把自己的服务升一个主版本号，不算点名。守 `StoredHistoryGateTest` `EventReadsTest`。
  解：原地改名，由唯一一个同类型的新属性注明旧名接管的，放宽类型的，旧值都读得全，照常放行；别名的其他改动一律要新修订号；这只管自己的历史，对外的读者由兼容检查另判。点名写在类的属性上，一次对用到它的所有事件都算数。
- 〔完整搬过来〕检查时已有的数据，检查通过后导入不再因它停下；检查后才写的，不认识就点名停下，不丢掉。值只按地图与文档写明的规则转换，其余原样；存不下的与不搬的，由检查逐项列出。守 `MappingCheckTest` `NineXExampleImportTest` `hostile.sh` `ci-scope.test.mjs`。
- 〔不停机、能退回〕相邻次版本的节点可以同时跑；对方写下而自己不认识的，要么处理对，要么留着并报出，不丢一部分就提交；用户写明退役的事件与字段，以及解里的两种除外。守 `NodeWireCompatibilityTest` `CommandMatrixTest` `SelfLogMatrixTest` `EventMatrixTest` `OlderSnapshotOfNewerCommitTest` `ScheduleJobsNodeTest` `ScheduledFieldAddedTest`。缺 两个已发布的 Wow 版本互升互退；跨服务调度的定时命令构建不提醒。
  解：事件里新加的带默认值的字段，旧节点可以不看，按自己的规则算，值留在日志里，它写的快照新节点不用；想让旧节点停下，就升修订号。定时命令里新加的字段，旧节点到点照发、值不生效：文档与构建提醒都写明，升完再用。
- 〔不用改〕正式接口在同一主版本内只增不减，含义以公开文档为准、不变。正式接口指 REST、配置键、存储与消息格式、Kotlin 与 TypeScript 的公开接口、视图定义、换肤用的样式变量与文档列出的指标名里，第一次随正式版发布时没有标明会变的那些；可以逐个标，也可以整包标。守 `checkKotlinAbi` `ContractEntryPointsTest` `FrozenHttpRoutesGuardTest` `ConfigurationMetadataTest`。缺 发版准入拿这些清单与上个正式版比。
  解：冻结一个名字，也冻结它带出来的全部类型。标明会变的，只免“不用改”这一句。Kotlin 接口按源码算，重新编译即可。业务代码指 Kotlin，它是唯一推荐的语言；Java 不作支持，10.0.0 发布时就这样标明。先加列再升级，不算改配置。
- 〔不用改〕支持的最低环境（数据库与它的客户端、JDK、Kotlin、Spring Boot）不抬高，只有一种情形除外，10.0.0 就标明：上游已停止修安全问题的，次版本可以抬高，提前一个次版本告知。守 `PostgresMinimumServerSqlTest` `PostgresServerVersionTest` `MongoServerVersionTest` `KafkaServerVersionTest` `ElasticsearchServerVersionTest` `ClickHouseServerVersionTest` `WowPluginTest`。
- 〔先只告警〕上个正式版能构建、能启动的写法，新版本才判得出错的，先只告警；会丢数据或越权的才当场拒绝。随新功能一起来的键与写法，当场拒绝。每个拒绝登记从哪版起、属于哪一种。缺 漏登记就红；拿登记与上个正式版比。
  解：写得进日志、重放读不回来的值，算丢数据。

## 代价与上限

守目标“安全演进多年”：历史只增，代价跟着涨，迟早停下。
- 执行一条命令、订阅处理一条提交，读多少都不随聚合的历史增长。快照被用户关了、存不下或暂时用不了时可以重放，占的内存不随历史增长。守 `KernelSnapshotTest` `KernelRoundTripsTest` `StreamingHistoryReplayTest` `SharedStateRebuildsTest`。缺 5 个与 500 个版本的聚合，不在缓存时读的行数相等。订阅落后于快照时除外：要从头重放那个聚合，只是慢，不占满内存。
  解：命令引出的后台补写不算在内，但命令不等它，它能续做，落后看得出。极少走到、有上限的重放（如转移归属后又重发）可以。
- 启动用时不随数据增长：建索引、追赶与回填都在后台做。做完前可以先不接流量，但就绪检查说明在等哪一项。守 `BacklogActivationTest` `HostQueryIndexesTest`。缺 100 条与 10 万条流上启动，读的行数相等。
- 读日志与读主题的次数不随订阅数增长，正在追赶的除外。守 `SharedTailTest`。缺 真实存储上 1 个与 20 个订阅，跟上之后读日志的语句数相等。
- 查询、内存队列、等待，以及答复之后还没结束的工作，默认都有上限；到了，有人在等的当场答复，没人在等的停下不再取，并看得出来。守 `QueryBudgetTest` `ExecutorTest` `WaitOptionsTest` `BlockedRelaySendTest` `SinkHeldBytesTest`。缺 扫描无上限的队列与等待，逐处写明由什么限住。
  解：流式查询的上限管一次取多少、一段多久，不管总数。定期重试不算等待，但看得出在等什么。

## 取舍与边界

- 〔默认选简单〕从能部署的服务或公开接口走不到的字段、端口方法、配置键、路由与公开选项不留，预留的也不留；只被测试用到，不算用到。已随正式版发布、又没有标明会变的，标明弃用，到下个主版本才删；为格式演进而留、并写明怎么用的除外（格式号、Manifest 的 `requires`、先读后写的那一版）。守 `KeyAndStorageReachabilityTest`。缺 读它的函数没人调的也报。
- 〔默认选简单〕新加的、为快而多出来的路径或模块，主题页写着事先定的门槛与单独量到的中位数；不到门槛的不留。缺 这类机制的名单，各附测量报告。
  解：为前提以外的事设防，几乎不花代价的可以。
- 〔边界〕外来数据守同样的租户隔离与脱敏；为它做的只有接入、隔离、脱敏，以及和领域数据连在一起看。守 `DatasetQueryBackendSpec`。
  解：分析目录给分析师的表做登记、算列与审批，是接入的一部分。

## 发布

守“例外由所有者逐条批准”：没查过，就不知道违没违反；没查出来，也不等于没有。
- **x.Y.0**：除获批的例外，没有已知违反；没写过这些代码、互不知情的人通审，连着两轮没有新的 high 及以上；到这一版该补的检查都已补上；`soak.yml`（按默认时长）、`mongo-cluster.yml`、`ga-e2e.yml` 与 `migration-rehearsal.yml` 在所发布的提交上通过。从 10.1.0 起，另与上个次版本互升互退；10.0.0 没有上个次版本，互升互退没有验证过，写进发布说明。
- **补丁版**：不比它要修的版本多违反一条；改到上面四个工作流所守内容的，要跑过对应的一项；没修的写进发布说明，安全类只报所有者。
- **候选版**：可以带着已知违反，写明不承诺兼容、不用于生产。

每条已知违反都有一个带 `violates-principles` 标签的公开 issue，写明是哪一条；安全类由 #9899 代表，只写数量与级别。改写基准或跳过用例的运行，不算通过。守 `release-admission.test.mjs`。
