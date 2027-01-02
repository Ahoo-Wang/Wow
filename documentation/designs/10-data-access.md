# 10 数据权限与敏感值

一个调用方看得到、改得了哪些聚合，看得到哪些字段，为什么这样定。谁认人、谁授权动作，见[安全](10-security.md)；怎么写策略，见文档站的[归属与访问](../docs/zh/guide/ownership.md)。

## 数据权限

访问属性是状态上标了 `@Access` 的成员，加上内置的归属与空间。服务给一种聚合至多一份 `AccessPolicy`，分读与写，拿它们与调用方的声明比。没给策略的用默认规则 `ScopeAccess`，它看来者的归属：作用域写了的，就比；没写而说了能碰整个租户的，不比；没写也没说的，只够得着不记归属的。以服务身份行事的，与没写归属的 `crossScope`，都算说了。空间写了才比；归租户所有的聚合不记归属，只比空间。没写也没说的，也读不到没盖过归属的事件，与没有归属列、也没绑定访问来源的数据集。给了策略，默认规则就不再比，要留着得自己写上 `ownerAndSpace`；标了 `@Access` 却没给策略，拒绝启动。缺的声明与缺的值，比出来两头都不成立，取反也不放行；由不含角色的事实重建的调用方（`Wow-Call`、`Command.recordedCaller`）的 `roles` 为 `null`（`hasRole` 答 `null`），声明式 `callerHasRole` 与 `allowIf(caller.hasRole(...))` 均判 `Unknown`，取反亦不放行；`"roles"` 不得作为属性或声明读取（`Caller`、`claim`/`claims` 与 `callerClaim`/`callerClaims` 均拒绝，声明式规则只通过 `callerHasRole` 检查角色，不支持直接拿聚合属性与 `caller.roles` 比较）；只有 `isNull()` 对空值成立，记录里没盖过这个属性的，它也不成立。

| 入口 | 拿什么比 | 不放行时 |
|---|---|---|
| 命令，决定之前 | 当前状态，先于“已删除”“版本不对”等判断；不许写，才问许不许读 | 也看不到的答“不存在”；看得到的、可以创建聚合的命令，答“不允许” |
| 命令，决定之后 | 创建了，或有策略而改了 `@Access` 的成员，拿决定后的状态再问一次写 | “不允许”，不追加。转移归属或空间不再问：那是有意送走 |
| 读最新状态 | 读到的那份状态 | “不存在” |
| 读某个版本、时刻与追溯 | 日志头上的状态 | “不存在” |
| 查快照 | 快照上的属性，编译成存储的过滤 | 查不到 |
| 查事件 | 每条事件流上盖着的当前属性 | 查不到 |
| 查数据集 | 每行所属聚合现在的属性，不看行写下时的；本节点（含服务调用方）也经本节点 `ReadAuthorizer` 与保留目标规则 | 查不到那一行；左关联的来源默认只遮住它的列。来源的服务不许读或本节点没有调用方身份可送，遮列的照遮，其余整个查询拒绝；问不到它，不论怎么关联，整个查询都拒绝 |

谓词有两处求值：命令由内核直接算；读由查询引擎执行，先问 `ReadAuthorizer`，再把谓词编译成过滤，按 ID 读也在内存里跑同一份。所以给了策略的服务，查询引擎要开着（`wow.query.enabled`，默认开）。两处与各数据库由 `AccessFilterSpec` 一张对照表守住。

事件流上的属性连同当前认领纪元（`access_as_of_epoch`，线上字段 `accessEpoch`）由提交时写下。以后变了，内置订阅 `wow.access` 按批把新值盖到以前的每一条上，晚几秒：本认领的流直接命中按 `(version, epoch)` 索引的缓存，无需查控制记录；非本认领或未盖章的流每批至多线性读一次控制记录，按归属决定快路径、跳过、重算或保留原提交纪元。盖章按 `(asOf, epoch)` 字典序推进，哪怕属性内容未变，更高纪元的盖章也会抬高纪元，故盖的途中又有提交，日志与 Elasticsearch 事件索引里最后也都是最新 `(version, epoch)` 的属性。模型新加了属性、`accessRevision` 升了、日志里有没盖过章的流，由后台的访问遍历补：访问遍历与快照维护共用上下文统一的 `<context>#model` 成员组（`<aggregate>@<stateRevision>/<accessSchemaHash>`），各管各的存储（访问遍历不再改写快照），等旧访问模式的节点都停了才通过整行 CAS（`replace`）认领新 `epoch` 开始，新节点启动时对异质遍历递增一次 `crossings` 以打破在途收尾，并发并存期间仅在 `crossings == 0` 时幂等置标；占用有上限，给命令让路，期间各节点的 Sink 要一样；进度怎么看，见[重建与重放](../docs/zh/operate/replay.md)。补完之前，没盖章的流按策略、归属或空间都查不到，缺新属性的只会少给；换了算法的仍按旧值判。存储盖不了章的，不许供事件查询，启动时拒绝。

内核与查询引擎不问策略的来者有三种，它们已受信：[派生的命令](02-write-path.md#派生的命令不查作用域)（Saga、补偿、定时，别的上下文经命令主题发来的也算）、以服务身份行事的、不带调用方的进程内读取。命令主题上既没有因果也没有调用方的命令，策略下一个聚合也碰不到，默认规则下只够得着不记归属的。`crossScope` 只换在哪里行事，不绕过策略；要放行某个角色，写在策略里。

### 能看能改，由状态里的访问属性和一份策略定

访问属性只随领域命令变，有事件留痕；授予与撤销都是业务事实，所以不另设标签、授权表或打标签的命令。读写共用一份策略；它由服务以 bean 给出，不进模型与 Manifest，因为它要看调用方的声明从哪来，那是部署的事。

- 没取：9.x 的标签加 ABAC，只管查询，缺声明、缺标签都放行；只收紧它的默认，仍管不到命令与历史；策略写成配置表达式，没有类型，难测；关系图式的授权（Zanzibar），要另一套存储与一致性协议，超出框架边界
- 守住：`HostQueryAccessTest` `AccessPoliciesTest` `KernelAccessPolicyTest`
- 来历：D390

### 历史按聚合现在的访问属性判，为此改写日志的一栏

撤销共享、转走归属，要对全部历史生效。这一栏由事实算出，不是事实；事件查询因此能下推，也不必先指定聚合。

- 没取：按提交时的属性判，撤销后旧历史仍看得见；查询时去连快照，日志与快照可以不在同一个存储；要求两者同库，限制部署，Elasticsearch 的事件索引也做不到
- 守住：`HostQueryAccessTest` `AccessStampingTest` `AccessStampsAmidCommitsTest` `EventLogAccessCases`
- 来历：D390 D402

### 聚合的访问策略只由拥有它的服务定，别处照规则判或去问它

宽表的行出自几个服务的聚合。无自定义 `ReadAuthorizer` 且值可按 JSON 线名写出的声明式规则随 `wow_catalog` 发布，各节点当场判；闭包、枚举声明比较或配了非 `ALLOW_ALL` 的 `ReadAuthorizer` 时按 `delegated` 发布，带完整身份、`caller` 与 `target` 问拥有服务（核验主体/租户/空间并准入目标），匿名与 `Wow-Call` 不收；按身份、目标与源租户缓存（默认 20 秒，至多 30 秒），过期问不到即拒。无权处置见第 11 页。

- 没取：受治聚合的数据集只由拥有它的服务提供，关联不了几个服务的表；只准写声明式规则，要查外部数据的没处写；写进数仓时就算好谁能看，撤销后旧行照样看得见
- 守住：`DatasetPolicyLayersWiringTest` `AccessResolveRoutesTest` `RemoteDatasetAccessSourceResolverTest`
- 来历：D390 D623

## 敏感值与个人数据

`@Sensitive` 分两级，答复里都遮罩。`CONFIDENTIAL` 从不参与筛选、排序与聚合；`DISPLAY` 默认也不比较，否则拿范围条件一步步试，就逼近了原值。描述符在每个受保护静态字段与动态映射模式（`dynamic[].sensitivity`）上给出 `sensitivity`（含 `comparable` 与 `aggregationFilterable`，后者由 `wow.query.sensitivity.display-aggregation-filterable` 决定且以 `comparable` 为前提），客户端与助手工具据此在发查询前收紧。遮罩不是加密：日志、快照、命令主题、定时与同步调用的命令，以及交给每个 `SinkProvider`（别家写的也算）的记录里是原值，靠各自的权限守；自定义路由自己拼的答复也不遮。

企业自己的数据集策略由 `DatasetPolicyResolver` 接入（代码注释里的 Layer 3；Layer 1 是随数据集发布的声明式规则，Layer 2 是去问拥有它的服务）：追加行条件、按列遮住或拒绝、给汇总设最小分组数（大于 1 就不许逐行读）。列名与别名按合并后的逻辑模型迭代解析到规范路径，须命中已声明字段、映射项、数组元素属性或开放自由对象，对未知列或结构化对象下未声明子键设非 `ALLOW` 限制时拒绝读取；动态策略只能收紧，不改变静态遮罩形态，动态 `MASK` 一律不可比较。最小分组数大于 1 时，`0` 与 `1..k-1` 给相同答复。以服务身份的、不带调用方的读不问它。

### 最小分组数大于 1 时，0 与小计数一律按低于门槛处理

`minGroupCount = k > 1` 下，计数在 `0..k-1` 均答 `0` 且 `exact = false`（入口 `countLimit` 已设且低于 `k` 时不论命中一律拒绝，不答 `0`），汇总里分组或任一指标计数低于 `k`（含 `0`）时隐藏该行；可能匹配 `0` 条的指标须单独成查。

缺组因此分不清是无记录还是被藏起；`dense` 空桶同样藏起。描述符对受限调用方写 `analysis.hidesGroups: true`，视图引擎据此把缺组画成空缺，不画成 `0`。

- 没取：放行指标计数为 `0` 的组或给 `0` 标 `exact = true`，会把无记录与少于 `k` 条区分开；只把单个指标置空，排序、`HAVING` 与派生指标仍会反映差异；在答复里标出藏了哪几组，等于说出它们有记录
- 守住：`DatasetMinimumGroupTest` `KAnonymityTest` `hiddenGroups.test.ts` `hiddenGroupsUi.test.tsx`

### 敏感值在哪，只由 Manifest 的 schema 说

存下的数据里没有标记，读取与发布都按 schema 的路径遮罩，所以安全不能靠“描述全对”：说不清的形状在构建时拒绝；读取时，schema 没声明的名字、种类不符的值去掉，不认识的事件与定时命令整个答 `null`；聚合测试拿真实的状态与事件再查一遍，遮罩后还搜得到原值就失败。

- 没取：写入时把敏感标记一起存下，要改存储与线上格式，也改变对敏感字段的查询；提交时比对写出的内容与 schema，描述错一处，命令就写不进去
- 守住：`DeclaredOnlyTest` `PayloadMasksTest` `SchemaConsistencyCheckTest` `UnmaskableShapesTest`
- 来历：D504 #7965

### 受信的读也默认遮罩，要 `DISPLAY` 原值须写 `revealed()`

受信的读，结果常常直接进了答复；默认给原值，字段哪天标成 `DISPLAY`，哪天就漏出去。替用户读的没有这个写法。`CONFIDENTIAL` 对谁都不给原值，服务自己也一样：要读回的密钥不放进状态。状态视图缓存存的也是遮罩后的值。`wow.query.sensitivity.display-shared` 关掉后，别的服务来要也不给；分析目录默认将其关闭，避免其他服务的 `DISPLAY` 原值经目录读出。服务以自身身份在内部端口读取数据集时，虽跳过访问策略与第 3 层动态策略，但仍限定在所指租户内，并受对端 `wow.callers.<service>.reads` 约束。

- 没取：受信的代码默认读到原值，靠写代码的人记得别返回
- 守住：`PeerRevealTest` `StateViewMasksTest`
- 来历：D451 #6509 #6583

### 发布的流写出时就遮罩，放不放开由发布方说

一条记录只写一次，给主题的每个读者，读的一方没法各自声明；写出去的值在保留期内一直留在 broker 上，谁读过也没有审计。所以 `CONFIDENTIAL` 总是遮罩，`DISPLAY` 除非聚合声明了 `@AggregateRoot(revealsDisplay = true)`；声明写进 Manifest，读的人知道拿到的是什么。`display-shared` 关掉时，声明了也照样遮罩。

- 没取：原样发布，由读的一方遮罩
- 守住：`PublishedSinksTest` `HostKafkaSinkTest`
- 来历：D452 #6586

### 客户端地址与 User-Agent 默认记下，但不出收到请求的服务

审计要答得出请求从哪来，当时没记，事后补不回，所以 `wow.http.client-facts.enabled` 默认开。它们是个人数据，进了日志就擦不掉，所以发布的流不带，ClickHouse 默认也不写（`wow.clickhouse.sink.include-client-facts`）；别的 Sink 拿到的是原样的，写不写由它定。地址默认取连接的对端；前面的网关会覆盖 `X-Forwarded-For`，才由部署的人打开转发头。

- 没取：默认不记，出了事查不到来源；日志里有什么就发什么，数仓默认留着，都是收不回的又一份；默认相信转发头，直接连上来的人就能写假地址
- 守住：`HostRequestFactsTest` `ForwardHeadersEnvironmentPostProcessorTest` `PublishedSinksTest` `ClickHouseSinkIntegrationTest`
- 来历：D297 D485 D493 #7194 #9535

### 事件不提供擦除，也不做加密粉碎

日志永久保存事实。密钥一销毁，那段历史就重放不出来，状态、投影与审计都断在那里。所以可能要按请求删掉的个人信息放在事件之外、删得掉的地方，事件里只留不透明的 ID。框架自己也照做：`Operator` 只记主体的 ID、租户，以及是不是到别的租户或作用域行事，不记名字与角色。

- 没取：加密粉碎；按请求擦除事件
- 来历：D175

### 视图工具守的是“不说出被隐去的值”，只看眼下的接线

仪表盘上一个筛选值该不该对助手隐去，由它此刻接到哪些字段判定，不记助手以前读过什么。所以工具的编辑若会拆掉最后一根说明“该隐去”的接线，而值还在，就拒绝，请用户先清掉或自己改；用户在界面上的编辑不拦。工具设的点击、下钻与标题，也不得把这个值带到别处。

- 没取：在视图工具里拦下对这类字段的比较；防猜靠数据源
- 守住：`withheldBoardEdits.test.ts` `withheldBoardWires.test.ts` `withheldElsewhere.test.ts`
- 来历：D646
