# Wow 设计页

这里写 Wow 10 现在怎么设计、为什么、没取什么。怎么用写在文档站，怎么干活写在 [AGENTS.md](../../AGENTS.md) 与 [CONTRIBUTING.md](../../CONTRIBUTING.md)。这个目录怎么写，只以本页为准。

## 有哪些页

| 页 | 写什么 | 上限 |
|---|---|---|
| [宪法](constitution.md) | 目标、价值与条文，高于一切；只有所有者能改 | 6 KB |
| [准则](principles.md) | 拿一份代码就能判对错的要求，各由哪个测试守；意思连同“解”只有所有者能改，“守”与“缺”随代码改 | 26 KB |
| [例外](exceptions.md) | 守不住哪句、为什么、何时结束；只有所有者能改 | 4 KB |
| [00 架构](00-architecture.md) | 总图，和换掉它要动好几页的决定 | 20 KB |
| [01 编程模型](01-programming-model.md)、[01 事件的演进与定时](01-events-and-schedules.md)、[01 预留键](01-reservations.md)、[02 写平面](02-write-path.md)、[02 路由与租约](02-routing-and-leases.md)、[03 日志与快照](03-log-and-snapshot.md)、[03 快照与历史状态](03-snapshots.md)、[03 日志的两种存储](03-stores.md)、[04 订阅](04-subscriptions.md)、[04 抄到别处：Sink](04-sinks.md)、[04 上下文之间与等待](04-contexts-and-waits.md)、[05 契约](05-read-and-contract.md)、[05 查询与客户端](05-queries.md)、[06 模块](06-modules.md)、[06 构建与配置](06-build-and-configuration.md)、[07 迁移](07-migration.md)、[08 数据协议](08-data-protocols.md)、[08 JSON 与数字](08-json.md)、[08 ClickHouse 的表](08-clickhouse-tables.md)、[10 安全](10-security.md)、[10 数据权限与敏感值](10-data-access.md)、[11 数据集与平台](11-datasets-and-platform.md)、[11 平台的服务](11-platform.md)、[11 AI 助手的工具](11-ai-tools.md) | 各管一块；改哪个目录先读哪页，见 AGENTS.md 的“Read this first” | 各 15 KB |

## 一页怎么写

- 写现在的样子，随代码在同一个 PR 里改；什么时候要改，见 AGENTS.md 的“How we work”。
- 页与代码对不上，先看这一句有没有宪法、准则或一条决定撑着：有，错的是代码；没有，才改页。
- 00 起的各页不写状态与日期；进度、待办与审查发现都在 GitHub 的 issue 里。还没有代码的设计也写在 issue 里，见 CONTRIBUTING.md 的“Records and issues”。
- 一件事只写在一页，别的页用一句话加链接。用户要照着做的，写在文档站，这里只写为什么。机制的细节留在代码注释里。
- 点名的类型、测试与配置键，在代码里要找得到；“没取”那一行除外。
- 每页不得超过上表的字节上限（`docs-layout.mjs` 守）。先压正文，仍放不下就按主题拆出一页，用同一个编号，两页的开头各说管什么；不靠删决定来省地方。

## 一条决定怎么写

三问全“是”才写：推翻它代价大吗？只看代码和测试的人，会不会想把它改回来？真的有别的做法落选吗？

    ### 结论本身就是标题

    理由，几句话。

    - 没取：落选的做法和原因；因性能落选的，写测得的数
    - 守住：会因此失败的测试名（有才写）
    - 来历：issue 或旧编号（有才写）

- 不超过 1,000 字节，正文不再重复它的理由。不编号：几个会话同时写会撞号。
- 只写在一页：推翻它要改哪边的代码，就写在管那边的页。
- 推翻一条，就地改写，旧做法移进“没取”。机制没了、被取代，或全由测试守住了，才删。

## 查决定

在仓库根目录列出全部决定：

```bash
awk '/^### /{h=$0} /^- Not taken|^- 没取/{print FILENAME": "h}' documentation/designs/*.md
```

代码里的旧编号怎么查，见 AGENTS.md 的“Old decision numbers”。
