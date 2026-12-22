# Storybook 维护约定

Storybook 是可运行的接入文档，也承载浏览器交互回归。目录按「导览 → 接入导览 → 首页 → 业务场景 → 能力 → 组件状态 → 真实后端」组织（[docs/scenarios.md](docs/scenarios.md) 第 5 节，次序由 `.storybook/preview.tsx` 的 `storySort` 定），代码按模块就近维护。

面向真实交易订单的场景化方案（零售数据集、能力到场景的对照、目录与迁移批次）见 [docs/scenarios.md](docs/scenarios.md)，第 1～6 批已落地（第 6 批把批 B、C、E 的参考线、框选、对数轴与导出图片放进零售场景，见它的 6.5）：零售数据集、数据源，以及「View Engine/业务场景/…」下的订单工作台、售后工作台、分析工作台、运单宽表与订单事件流（各有一个轻量孪生，断言种子定下的黄金值）；第 4 批是三块仪表盘、两张嵌入页与首页的运营日报，决定与偏差见它的 4.2；第 5 批是目录与导览，见它的 5.4。展示用零售数据，回归夹具不动，孪生不一定用和展示一样的数据（例如「能力/长时间轴」的展示是零售的日 GMV 与逐时 GMV，孪生仍是一年与一万天的每日发货）。

## 示例与回归

- `*.stories.tsx`：展示组件、初始参数、说明和可手动操作的场景。允许初始化读取和无副作用的渲染断言。
- `*.test.stories.tsx`：导入展示故事，复用参数和演示实现，安装复杂 `play`。使用 `['!dev', '!autodocs', 'test']`，保留测试执行并隐藏默认导航与文档入口。
- 孪生太大时按关注点拆成几个 `<名字><关注点>.test.stories.tsx`，**沿用同一个 `title`**，故事 id 因此不变；几份共用的读屏助手放在旁边一个不是故事的模块里，只给它们用。记录工作台就是这样拆的：`RecordWorkbench.test.stories.tsx`（各状态）与 `RecordWorkbench{Table,TableSettings,Layout,Actions,Views,Sidebar,Filters,Toolbar,Theme}.test.stories.tsx`，助手在 `recordWorkbenchTest.ts`。
- `*.play.ts`：较长交互需要单独成文件时的具名实现，就近维护（目前没有这样的文件，`play` 都写在孪生故事里）。不要求为简单断言单独建文件。
- `shared/`：只有真实复用的场景外壳（View Engine 全部场景的宿主应用外壳 `AppShell`，其余包的文档场景外壳 `ScenarioFrame`）和 Ant Design Provider。模块显式声明装饰器，不通过故事标题选择 Provider。

普通展示不能依赖自动测试来创建初始数据或完成异步请求。打开页面后，筛选、保存、创建和删除均由使用者触发。

## 文档与状态

**默认预设是 `neutral`**（2026-09-25 起曾是 `porcelain`，它移出包后改回）：工具栏「Preset」打开时是 `neutral`，就是引擎自己在宿主不挂预设时的样子（`stories/view-engine/presets.ts` 的 `DEFAULT_PRESET` 即 `ENGINE_PRESET`，工具栏选它就是不挂属性）；选别的一项时挂在 `<html>` 的 `data-fve-preset` 上，与宿主挂的方式一样。工具栏在两套内置预设（`neutral`、`contrast`）之后列着示例宿主主题「porcelain (example)」（`EXAMPLE_THEMES`）：`stories/view-engine/host-theme/porcelain.css`，曾是内置预设，整份留作宿主可以抄走的预设，由 preview 加载，与 `acme.css` 并排。讲引擎自己样子的故事用 `globals: { fvePreset: ENGINE_PRESET }` 钉在不挂预设的页面上，并在旁边写明为什么：`neutral` 的值（`NeutralUnchanged`）、neutral 描边的筛选条（`FilterChipEdges*`；示例主题 `porcelain` 的筛选条是填色、按设计不画边）、shadcn 桥接（只在不挂预设时生效）。主题一览、逐套预设与对比度矩阵也钉在不挂预设的页面上：每套预设要像宿主只选了它那样画。其余故事一律跟着工具栏选的预设跑，在哪一套下失败都是缺陷，修而不钉；改 `<html>` 上 `data-fve-preset` 的故事结束时放回原来的值，不是拿掉。

文档页跟着工具栏的明暗走：`.storybook/ThemedDocsContainer.tsx` 读同一个 `theme` 全局，暗色时用 Storybook 的暗色文档主题，并像 `withMode` 一样在 `<html>` 上挂 `.dark`（不挂载故事的文档页——导览——没有装饰器会替它挂）。

`.storybook/DocsPage.tsx` 使用原生文档块展示一个主示例、参数和独立场景链接，避免将所有场景同时挂载。业务场景、首页与两个嵌入组件的文档页，「Show code」显示的是宿主那一侧的真实源码：场景文件自己（`?raw`）去掉目录条目（`description`、`meta` 与故事）之后的导入与组件，看板场景再加上 `retail/RetailHost.tsx`（`hostSource.ts`，`hostSource.test.ts` 守着切法）；不这样，它只会打出一行 `<OrderScene />`。

**接入导览**（`Integration.mdx`，附在 `Integration.stories.tsx` 上，目录里紧跟导览）是给宿主研发的五步，照引擎推荐的接法（[host-integration.md](../wow-view-engine/docs/design/host-integration.md)）：`defineView` 从提交的描述快照（`ordersDescriptor.json`）声明定义、口径写 `text(key)`；注册资源、接上数据（wow-client 的快照查询客户端与 `describe`）；`ViewHost`（路由端口、主题两条路、`colorMode`、`bind`）；声明式操作（`actions()`，命令经 `CommandStage.SNAPSHOT` 发出；`slots` 只作逃生口）；页面上用 `useViewNavigation` 画导航、`DataWorkbench` 只给 id。页上引用的是 `view-engine/integration/` 里的源文件本身，它们参加类型检查；示例故事把 `OrdersHost` 与 `OrdersPage` 原样挂上，只把数据源换成 `/testing` 的 `memorySource` 上的十二张示例单、命令改的也是它们，路由是 `memoryRouter.ts` 的内存路由（Storybook 没有 react-router，真实宿主写 `useReactRouter()`）；`integration.test.ts` 用 `admit` 核对定义与措辞、用 `actionHarness` 核对操作。改接入写法时改这几个文件，页面跟着变。

**图型全景**（`Showcase.stories.tsx`，板子在 `retail/showcase.ts`）是给宿主研发看引擎能画什么、也能拿去做业务演示的一块看板：22 种图型各用一次，标题就是它回答的问题，分四个页签。「能回答」的图引用已存分析，其余建成板上自有的面板（只取完整月、完整周；雷达只用比率；平行坐标只画 5 个渠道；K 线是近一年卖得最多的「长绒棉毛巾 单只装」每周的成交单价，所以订单行上抄了一份下单时刻 `placedAt`）。展示故事的地图从 DataV 下载边界、要连外网，所以标了 `!test`；回归孪生 `Showcase.test.stories.tsx` 注册自己的合成小地图，逐页签断言每张图画成它的图型、`data-drawn`、摘要句有读数，1440 与 390 宽不横向滚动，点省份整板联动；`retail/showcase.test.ts` 在 node 里守着「22 种各一次」、完整月／周与每张自有面板的口径。K 线要红涨绿跌，故事在 `<html>` 上挂 `data-fve-change-colors="red-up"`（`changeColors.ts`），结束时放回原值。

**导览里的数与名字不手写**：七处异常的答案、数据集的规模、图型与分析的个数都经 `retail/guide.ts` 读出——答案把那张已存分析的配置用引擎的 `compileAnalysis` 编成查询、交给场景用的同一个数据源当场作答，名字读视图与面板自己的标题、枚举的标签，「（空）」读引擎的文案。`retail/guide.test.ts` 守着答案里的判断（是哪个商品、哪家承运商、哪一天），以及每个零售场景开头 `RETAIL_DATA_NOTE` 与板子场景服务行 `BOARD_FIXTURE` 里的规模。场景文档页的描述也一样：读数（「约 N」、单数、张数、不是目标或红线的百分比）只能是插进去的黄金值（`retail/goldens.ts`）或导览的计数，要查询才得出的读数不写；`retail/descriptions.test.ts` 读每个场景的 `description`，见到手写的读数就失败。

修改全局 fetch 或 Viewer 默认注册器的示例使用独立 iframe，并通过 `beforeEach` 返回清理函数。共享夹具的数据可以复用，可变状态不能跨场景共享。未知来源的请求交给原始 fetch；受控失败只作用于示例 API。

View Engine 的故事在 `view-engine/`，目录分五块：**导览**（`Intro.mdx`，一页文档，Storybook 打开时就在这一页；紧跟着的是给宿主研发的**接入导览**与宿主的**首页**）；**业务场景**（零售数据集上的四块板、五个工作台、两张嵌入页与图型陈列）；**能力**（一项能力一页：显示收口、参考与算出的系列、长时间轴、框选与追问、板上的搜索、随部署收窄、数据集集成、主题与预设、地图、元素内检索、金额与小数）；**组件状态**（记录工作台、分析工作台、仪表盘、EmbeddedView、EmbeddedDashboard、筛选编辑器，每个故事只呈现一种状态：有数据、空结果、加载中、查询失败、待修复、面板不可用；「声明式操作」只有回归故事）；**真实后端**。目录之外还有 `分析视图/长表`（长表格的渲染与键盘）与只有回归的 `回归夹具/补偿/…`。一个故事只进一处，次序由 `.storybook/preview.tsx` 的 `storySort` 定。导览里的链接可以指向回归故事（`!dev` 只把它们藏出侧栏，地址照样打开）：新能力的入口在那里时，导览就链过去。组件状态的状态由 `fixtures.ts` 里的假数据源决定，引擎与存储每次挂载都新建，因此保存、改名与删除是真写入，也不会跨场景残留。

假数据源按引擎实际发出的查询作答：`rowSource.ts` 只是视图引擎公开入口 `@ahoo-wang/wow-view-engine/testing` 的 `memorySource`加上「同一个聚合只算一次」，补偿控制台的 e2e 桩用的也是它，宿主测试也用它——Wow 的查询语义在内存里只有这一份。它按 MongoDB 上的 Wow 服务作答：筛选翻译成 `wow-mongo` 编出的 MongoDB 谓词交给 `mingo`，排序、分页、投影同样；聚合按 Wow 的规则在 JS 里分组（`elements`、四种分组、`dense`、带自身条件的指标、`DERIVED`、`having`、先排序再按分组别名升序的次序、缺省 `limit` 100、日期分组缺省 UTC），所以表格、汇总行和图表就是这些条件选出的结果，不预聚合。语义由视图引擎的测试对着 `wow-tck` 的 `FilterSemantics` 语义矩阵与查询 TCK 的聚合用例逐条守着（`typescript/wow-view-engine/test/testingFilterSemantics.test.ts`、`testingAggregationTck.test.ts`、`testingMemorySource.test.ts`），做法与承诺见视图引擎 README「Testing a host: an in-memory source」。`BEFORE_NOW`/`AFTER_NOW` 读数据源自己的钟（`rowSource(rows, { now })`，缺省 `Date.now`；零售与补偿首页的数据源钉在各自夹具的「现在」）。翻译不了的算子直接报错，表现为查询失败，而不是给出一个看似合理的错误答案。每个界面的 `*.test.stories.tsx` 断言这些结果；`rowSource.test.ts`（vitest 的 `unit` 工程）只守故事这一侧加的东西。

### 假数据源的速度

零售数据集约 2 万张子订单（[docs/scenarios.md](docs/scenarios.md) 2.8）。内存数据源在筛选前后加了四样东西，都不改变答案：

1. **时间列存成纪元毫秒**，和 Wow 快照一样；分桶与切片直接读数字，不逐行解析文本。
2. **日期桶按日历日缓存**：一天以上的桶都从本地零点开始，所以桶是那一天的属性。每个 (单位, 时区) 每个日历日只换算一次，之后查表；一天以内的桶从当天零点按宽度数（那天没有调表时），调表的那天逐行读墙上时钟。缓存按 (单位, 时区) 共享，与字段无关，因为桶只由日历决定。
3. **按时间列切片**：`rowSource(rows, { timeField: 'firstEventTime' })` 让行按这一列排好序；筛选顶层 AND（嵌套的 AND 会展平）里对这一列的 `GT`/`GTE`/`LT`/`LTE`/`EQ`/`BETWEEN` 数字条件先二分切出那一段，完整的筛选仍在这一段上跑一遍。不传 `timeField` 时行的顺序与行为都和以前一样，现有夹具都没有传。
4. **同一个数据源实例里，相同的聚合查询只算一次**（以查询的 JSON 为键，每次返回一份副本）。

实测（2026-09-24，Apple Silicon 笔记本；数据是 `generateRetail()` 默认 showcase 规模的全部子订单，20,360 张，Chromium 里生成一次约 100 ms；见 `rowSource.bench.ts`）：

| 场景（中位数）                                                                          | 改前（Chromium） | Chromium | node 24 |
| --------------------------------------------------------------------------------------- | ---------------- | -------- | ------- |
| 筛选（状态不在待付款与已取消）加 `$group`（按渠道：计数、实付合计、买家去重），不限时间 | 25 ms            | 27 ms    | 43 ms   |
| 按天分桶跨 25 个月（约 750 个桶），全部行                                               | 1039 ms          | 23 ms    | 37 ms   |
| 运营日报的 8 个面板，新数据源第一次作答（含建源排序约 2 ms）                            | 3285 ms¹         | 48 ms    | 73 ms   |
| 同一数据源再答一遍这 8 个面板（记忆）                                                   | —                | <0.1 ms  | <0.1 ms |

¹ 改前不能答 `dense`、`PERCENTILE`、`STDDEV`，这一格是去掉它们之后的 8 个面板（改后同样的查询 40 ms）。8 个面板是：昨日指标卡与前一日对比（各一条合计）、昨日逐时（`HOUR`，dense）、近 30 天逐日（`DAY`，dense）、近 30 天渠道构成、近 30 天省份前 10、全量状态分布、按月趋势（含中位数与标准差）。

只有筛选加分组、不涉及时间的查询，速度与改前相同：瓶颈在 mingo 的 `$match` 与分组（表是 2026-09-24 用 mingo 的 `$group` 量的；2026-09-27 起分组按 Wow 的规则在 JS 里做，同一台机器上 node 24 重测为 26 ms、23 ms 与 45 ms），这正是不预聚合要付的代价，仍在方案估的 30～80 ms 以内。改前慢的是逐行做时区换算的日期分桶，一块带趋势的板要三秒多。这里只量数据源作答，不含图表绘制；整块板画完的时间由首页的孪生量（第 4 批）：从页面第一次渲染到 8 张卡、4 张图与明细都画完，本机 Chromium 约 560～870 ms（含冷启动时生成数据集），孪生只守 6 秒的回退护栏。

复现：`pnpm --filter wow-storybook exec vitest bench --run --project=unit`（node）。

## 宿主外壳

View Engine 的每个场景都放在宿主应用里评判：`shared/AppShell.tsx` 画出宿主自己的顶部导航与左侧应用导航（可折成图标），视图引擎只是中间那一块——真实产品里它从来不是一整屏，只对着白底或文档框评判它的观感是对错了地方。外壳是宿主的标记，经 `fve-tokens` 读主题 token，明暗两套随之成立。

**宿主的标记只读 token，不写引擎的工具类**（公开的 CSS 只有 token）：外壳与各场景里宿主自己的页面（页头、资料卡、地址行）写宿主自己的工具类 `host:`——`.storybook/host.css` 是宿主自己的一份 Tailwind（前缀 `host`，只扫 `stories/`，主题把 `--color-card` 之类映射到 `fve-tokens` 声明的 shadcn 名 token），正是主题指南「Your own chrome」教宿主的写法；`fve:` 工具类是引擎自己的，只在引擎的组件写着它时才在样式表里，宿主写了就可能在下一个版本失效。唯一的例外是 token 类 `fve:bg-canvas`（成组的底，`AppShell` 的 `grouped` 与卡片式的宿主页面用它）。断言引擎自己元素上的 `fve:` 类的回归故事不在此列——那是引擎的标记。

- **导航**第一项是单独的「首页」（不在任何分组下，宿主打开时就在那一页），其后按目录的四块分组列出其余 View Engine 场景（「业务场景」里的五个零售工作台由引擎的导航数据 `useViewNavigation` 推出：`shared/sceneNavigation.ts` 把每个工作台的资源 `bind` 到它的故事，路由端口读 Storybook 的 `?path=`）：业务场景（运营日报、销售复盘、履约与售后、图型全景、订单工作台、售后工作台、分析工作台、运单宽表、订单事件流、会员详情页、订单详情页）、能力（显示收口、参考与算出的系列、长时间轴、框选与追问、板上的搜索、随部署收窄、数据集集成、主题与预设）、组件状态（记录工作台、分析工作台、仪表盘、嵌入视图、嵌入仪表盘、筛选编辑器）、真实后端（每个服务一组——客户、交易订单、商品定价——各有快照控制台与事件流分析台）。导览是一页文档，不是宿主的页面，不进这列导航。每项链接到该场景的第一个故事，当前场景标 `aria-current="page"`；图标与工作台里视图种类的图标一致（`ui/kit/kinds.ts`）。链接写成 `./?path=/story/<id>`（`target="_top"`）：锚点在 `iframe.html` 里，它所在的目录就是 Storybook 的根——本地是 `/`，GitHub Pages 上是 `/storybook/`——写成 `/?path=` 会在 Pages 上跳出 Storybook。
- **首页**（`view-engine/Home.stories.tsx`，目录里导览之后的第一项）是宿主应用的落地页：栖木生活的**运营日报**（[docs/scenarios.md](docs/scenarios.md) 4.1、6.3）。宿主画页头「运营日报」、读的是哪一天、数据截至何时，以及宿主自己的「催发货（超时 N 单）」；下面整块是 `EmbeddedDashboard` 嵌入的「运营日报」板（`interaction="interactive"` + `expandable`：只读的报告，嵌入一律不写）——8 张指标卡、逐时 GMV、渠道分布（点一根柱交叉筛选）、「付款超过 48 小时仍未发货」明细（接板上的搜索筛选）、售后退款最多的商品（点一个去销售复盘）与值班手册。离开这块板的路经宿主的路由（`retail/RetailHost.tsx`）：追问与「在工作台中打开」进宿主的订单工作台，行上有「催发货」「订单详情」。数据是零售数据集，时钟钉在 2026-09-22 10:00 Asia/Shanghai；四个状态变体（加载中、一个面板出错、没有权限、没有数据）各一个故事。回归孪生 `Home.test.stories.tsx` 断言黄金值（`retail/goldens.ts`）、A7、只读、搜索、交叉筛选、追到订单、四种状态与手机宽度。原来的补偿概览现在是回归夹具 `CompensationOverview.test.stories.tsx`（见「补偿域的回归夹具」）。
- **「服务」一行与环境标记**说的是场景真实连接的东西：真实后端写 `host` 并标「测试环境」，夹具场景写各自的数据源（如「内存 ViewStore · 六条订单」）并标「示例数据」。不放假条目。
- **页面区有确定的高度**，像宿主的内容区一样：工作台填满这个高度（包里只有一种高度布局：永远填满容器，容器没高度时停在 36rem 保底），页脚（合计与分页）贴在底边；比页面区高的内容在页面区里滚动，顶栏不随之滚走。首页、嵌入视图、嵌入仪表盘（一张客户详情页）和筛选编辑器用 `padded`，得到宿主给页面的留白。
- 全部场景 `layout: 'fullscreen'`。场景说明——领域、摘要、数据源、准备、操作、观察——写在文档页（`parameters.docs.description.component`），不再压在画布上方。回归孪生显式写 `parameters: { ...displayMeta.parameters }`：Storybook 会把孪生文件自己的注释写进其 meta 的 `parameters`，只靠展开会被整个替换，全屏布局随之丢失。
- 专门验证「容器没高度」的回归故事自己把工作台放进按内容定高的外层（`HeldAtItsFloor`：停在保底高度、页脚仍贴底），不借外壳的高度。
- 其余包（`http/`、`events/`、`react/`、`storage/`）的故事是接入文档，仍用 `ScenarioFrame`：标题、摘要、夹具与 Setup／Action／Observe 三格。

## 真实后端

按「服务 → 场景」组织：一个真实服务一组，组里每个场景是这个服务上的一种观察方式，场景内部记录视图与分析视图同在一个工作台。

**客户**是 CRM 服务（`customer` 聚合）这一组，同样两个场景，只读：

`view-engine/CustomerDataConsole.stories.tsx` 是客户的**快照控制台**：客户明细、公海（没有负责人的客户）、最近变更、已禁用，以及按负责人／行业／租户分布、联系人按决策角色、每日新增客户。联系人是数组 `state.contacts`：按联系人筛选是元素匹配，按联系人分析展开数组、以联系人为计数单位。字段定义按 `GET /customer/snapshot/schema` 人工对齐，见 `customer.ts`。

`view-engine/CustomerEventStreamConsole.stories.tsx` 是客户的**事件流分析台**：客户历史（按客户 ID 填写的模板）、归属变更、联系人变更，以及事件类型分布、每月事件量、每日新建客户、变更最多的客户。31 种事件的名字由定义按事件本身写（服务 Schema 给每种事件的标题都相同），见 `customerEvents.ts`。

**交易订单**是交易服务（`trade_order` 聚合）这一组，同样两个场景，只读：

`view-engine/TradeOrderConsole.stories.tsx` 是订单的**快照控制台**：待处理（等评审或改单）、待付款、已取消，以及按状态分布、每日下单、客户排行、商品排行。订单行是数组 `state.items`：按订单行筛选是元素匹配，按商品分析展开数组、以订单行为计数单位；金额按元计。字段定义按 `GET /trade_order/snapshot/schema` 人工对齐，见 `tradeOrder.ts`。

`view-engine/TradeOrderEventConsole.stories.tsx` 是订单的**事件流分析台**：订单历史、评审驳回、改单、取消与关闭，以及事件类型分布、每日事件量、变动最多的订单。29 种事件同样由定义命名，见 `tradeOrderEvents.ts`。

**商品定价**是定价服务（`product_pricing` 聚合）这一组，同样两个场景，只读：

`view-engine/ProductPricingSnapshot.stories.tsx` 是定价的**快照控制台**：生效中、半年内到期、已停用或过期，以及按状态分布、价格区间分布、各品牌价格、货期类型分布。字段定义按 `GET /product_pricing/snapshot/schema` 人工对齐，见 `productPricing.ts`。

`view-engine/ProductPricingEvents.stories.tsx` 是定价的**事件流分析台**：定价历史、状态变更，以及事件类型分布、每月／每日事件量、改动最多的定价，见 `productPricingEvents.ts`。

- 这些场景与其余 View Engine 场景一样放在宿主外壳里（见上一节）；「服务」一行就是场景连接的 `host`。
- 服务地址是故事的 `host` 参数，可在 Controls 面板随时切换；初始值取环境变量，未设置时为开发集群（`dev` 命名空间）的服务地址。同一个服务的两个场景共用一个地址：

  | 服务        | 环境变量                     | 默认（dev 集群）                               | 端口转发时              |
  | ----------- | ---------------------------- | ---------------------------------------------- | ----------------------- |
  | 客户（CRM） | `STORYBOOK_WOW_CRM_HOST`     | `http://crm-service.dev.svc.cluster.local`     | `http://localhost:8085` |
  | 交易订单    | `STORYBOOK_WOW_TRADING_HOST` | `http://trading-service.dev.svc.cluster.local` | `http://localhost:8088` |
  | 商品定价    | `STORYBOOK_WOW_PRICING_HOST` | `http://pricing-service.dev.svc.cluster.local` | `http://localhost:8089` |

- **在本机跑起来**：能解析 `*.dev.svc.cluster.local` 的机器（接入了集群网络或 DNS）直接在仓库根运行 `pnpm --filter wow-storybook storybook`（`http://localhost:6006`），打开导航里「真实后端 · …」的场景即可。解析不了集群地址的浏览器（如桌面应用的内置浏览器），先把要看的服务转发到上表「端口转发时」一列的端口（集群内地址不带端口，即服务的 80 端口；需要能访问 `dev` 命名空间的 kubeconfig），每条一个终端、一直开着：

  ```bash
  kubectl -n dev port-forward svc/crm-service 8085:80
  kubectl -n dev port-forward svc/trading-service 8088:80
  kubectl -n dev port-forward svc/pricing-service 8089:80
  ```

  再以对应的环境变量启动（如 `STORYBOOK_WOW_CRM_HOST=http://localhost:8085 pnpm --filter wow-storybook storybook`），或打开后在 Controls 面板改 `host`。场景连不上时画的是查询失败，不是空结果——先看集群地址能否解析、端口转发是否还活着。

- 事件类型写的是类的全名，根包名只在 `stories/view-engine/eventPackage.ts` 里写一次：默认 `com.example`，录制服务用的就是它。事件流分析台连自己的服务时，用环境变量 `STORYBOOK_WOW_EVENT_PACKAGE` 换成那些服务的根包名；不换，事件照样读得出来，只是显示类的全名，按事件类型筛选也对不上。
- 客户、交易订单与商品定价只读，不发命令。
- 真实数据每次都不同，这些故事标记为 `!test`，不进入回归测试；文档页用 `docs.autoMount: false` 只列出场景链接，不挂载示例，因此打开目录不会调用服务。
- 变的只是数据；定义、系统视图和读取数据的方式是确定的，View Engine 的规则一变就可能让它们失效。每个场景都有一个回归孪生故事（`*.test.stories.tsx`），指向录制服务：`recordedWowService.ts` 用 `rowSource` 按服务的方式应答一个查询资源的 `paged`／`cursor`／`aggregation`（包括元素展开）。客户、交易订单与商品定价各有自己的录制服务（`customerService.ts`、`tradeOrderService.ts`、`productPricingService.ts`），录了快照与事件流各几条——形状照服务的，名称、编号、价格与时间都是编的；录制服务按服务的方式计算去重计数（`DISTINCT_COUNT`，由 `rowSource` 应答）。这类失效因此在 CI 里暴露，不必等有人打开目录才发现。

## 补偿域的回归夹具

补偿域的场景只留引擎回归要的部分：失败的执行、补偿命令和事件流，收成三个只有回归的文件，按 V10 服务的路由与问题（problem）作答，标题都在 `View Engine/回归夹具/补偿/…`，标签 `['!dev', '!autodocs', 'test']`，不进目录与宿主导航：

| 文件                                     | 夹具                                                                                            | 守的是引擎的                                                                                                                                  |
| ---------------------------------------- | ----------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------- |
| `CompensationWorkbench.test.stories.tsx` | `compensation.ts` 的定义，`compensationService.ts` 录的五次执行，三条补偿命令按服务的规则改它们 | 宿主声明的命令（`record.actions`、`actions()`）在行上与选择上、结果条、`rowFields`、键盘进出详情、条件值取自数据（`TERMS`）、标题栏的短语搜索 |
| `CompensationEvents.test.stories.tsx`    | `compensationEvents.ts` 的事件流定义，`compensationEventsService.ts` 录的八条事件流             | 事件在数组 `body` 里：按元素类型读的列、元素匹配的条件、展开计数的分析、逐元素的详情、聚合回来的日期                                          |
| `CompensationOverview.test.stories.tsx`  | `compensationBoard.ts` 的板与八月以来的执行，时钟钉在 2026-09-22 10:00 Asia/Shanghai            | 跨定义的面板引用与相对日期、每个面板的黄金值、面板里固定列不压别的列、嵌入的只读报告与铺满屏幕                                                |

这些是引擎的夹具，不是产品：定义只保留这些故事断言到的部分，与控制台的定义**有意漂移**——产品改视图不该动引擎的回归，引擎的回归也不等产品。每个文件的注释都写明这一点。

## 视图存储服务的回归夹具

`view-engine/WowViewStore.test.stories.tsx`（标题 `View Engine/回归夹具/视图存储服务`，标签 `['!dev', '!autodocs', 'test']`，不进目录与导航）让记录工作台跑在 Wow V10 上：视图、偏好与系统视图经 `@ahoo-wang/wow-view-store` 的 `WowViewStore` 存在 V10 视图存储里，行经数据集的查询客户端（`DatasetClient.dataset(…)`，它本身就是数据源）走 V10 的数据集查询路由（`POST /wow/dataset/sales/orders/query`）。

- **服务端**是 `wow-view-store` 自己的单元测试用的内存替身（`typescript/wow-view-store/test/support/fakeViewStore.ts`，按工作区路径引入），由故事的 `beforeEach` 装成页面的 `fetch`，结束时放回原来的。它照真服务端的路由、`Wow-Scope`、`Wow-Request-Id`、`If-Match` 与 problem 作答；真服务端由 `typescript/integration-test` 的 `pnpm test` 守着同样的行为。
- **数据**是订单夹具的六张单（`rowSource`）；一个配置的系统视图，一个共享视图与一个个人视图在 `beforeEach` 里经 store 写入。
- **三个故事**：列出并查询（系统视图路由、以调用者与 `(shared)` 各查一次快照、数据集的 `paged`）；保存共享视图（`save-view` 带 `If-Match`、`(shared)` 的 `Wow-Scope` 与请求 id）；设为共享再设为个人（`share-view` 以所有者身份发出并等 `ViewAudienceSaga`，`claim-view` 以 `(shared)` 发出）。

## 严格 CSP

`view-engine/StrictCsp.test.stories.tsx`（目录里是「能力/严格 CSP/回归」，不进导航）在视图引擎 README「Content Security Policy」那条策略下走一遍引擎，出现一次违规就失败。策略由 `strictCsp.ts` 在每个故事开头以 `<meta http-equiv="Content-Security-Policy">` 装到页上，nonce 照 Vite 的约定写成 `<meta property="csp-nonce">`；装上先放一段不带 nonce 的 `<style>`，确认它被拦，证明策略生效，再监听 `securitypolicyviolation`。策略装上就收不回，所以只装在这一个文件的页上：测试运行器一个文件一个框架，别的故事不受影响。装之前页上已有的东西（测试框架的脚本、预览导入的样式表）不判；唯一放过的是 a11y 插件视觉模拟器插进 `<body>` 的带 `style` 的标记，按报告它的文件点名。

十个故事，每个只走一段，都远在单个故事 15 秒的上限之内（CI 上一个故事走完 22 种图型曾超时）：记录工作台分两个（拖一列、下拉选汇总；拉宽一列、改每页条数、看详情、导出 CSV）；图型全景的四个页签各一个，每张图浮出提示框，四页合起来正好 22 种图型；从柱上点省份筛整板；分析工作台的 SVG、PNG、CSV 三种导出；搭板分两个，都开在最轻的「地域与转化」页签（真指针移动与缩放面板并保存；拖动标签页、新建分析并保存）。在 1440×900 下跑，窄于 `md` 的看板是一列，没有可拖的面板。

## 本地门禁

合并前在本机跑齐下面每一条，**每条单独看退出码**（`命令 > 日志 2>&1; echo "名字 exit $?"`），全部为 0 才算过——view-engine 的 `pnpm test` 末尾还有一段 `test:type`，只 grep 测试摘要会漏掉它的失败。View Engine 包自己的约定见 [`typescript/wow-view-engine/docs/design/README.md`](../wow-view-engine/docs/design/README.md#本地门禁)。命令都在仓库根运行。

**0. 先构建依赖（新 worktree 必做一次）。** 各包之间按 `dist/` 互相引用，没构建时 vitest 报 `Failed to resolve import "@ahoo-wang/wow-client"`，`typecheck` 找不到类型声明：

```bash
pnpm install
pnpm build:typescript
```

**1. 改动所在的包**（以 `typescript/wow-view-engine` 为例，在包目录里运行）：

```bash
pnpm lint:check   # eslint，--max-warnings 0
pnpm test         # vitest + 覆盖率阈值，然后 test:type（三个 tsc 工程）
pnpm build        # vite build，然后 test:package 检查构建产物
```

覆盖率阈值写在包的 `vitest.config.ts`，不达标时 `pnpm test` 非零退出，即使每个用例都绿。

**2. 故事门禁：**

```bash
pnpm --filter wow-storybook lint
pnpm --filter wow-storybook typecheck   # 对照第 0 步构建出的类型声明
PLAYWRIGHT_BROWSERS_PATH=$HOME/Library/Caches/ms-playwright-user pnpm --filter wow-storybook test
```

`test` 在无头 Chromium 里跑每个 `*.test.stories.tsx` 的 `play`（`vitest.config.ts` 的 `storybook` 工程，`@vitest/browser-playwright`），并在 node 里跑 `stories/**/*.test.ts` 的单元测试（`unit` 工程，Wow 的包按源码解析，不需要先构建）。它要的 Chromium 版本跟随 `playwright` 的版本；默认缓存 `~/Library/Caches/ms-playwright` 可能是旧版本，也可能归 root 所有、装不进新版本，此时测试一启动就报找不到浏览器。办法是把 Chromium 装进一个自己拥有的目录，之后每次运行都用同一个 `PLAYWRIGHT_BROWSERS_PATH` 指向它：

```bash
PLAYWRIGHT_BROWSERS_PATH=$HOME/Library/Caches/ms-playwright-user pnpm --filter wow-storybook exec playwright install chromium
```

机器同时跑多组测试时给 vitest 限并发，例如 `pnpm --filter wow-storybook test --maxWorkers=3`（view-engine 的 `pnpm test` 同理拆成 `pnpm exec vitest run --coverage --maxWorkers=3` 加 `pnpm test:type`，两个退出码都要看）；某个故事因超时失败，先单独重跑那一个文件再判断是不是真失败。也可以照 CI 分成四片跑，每片单独看退出码（分法见下面「CI」）：

```bash
for n in 1 2 3 4; do
  PLAYWRIGHT_BROWSERS_PATH=$HOME/Library/Caches/ms-playwright-user pnpm --filter wow-storybook test --shard=$n/4 > "${TMPDIR:-/tmp}/storybook-shard-$n.log" 2>&1; echo "shard $n exit $?"
done
```

**3. 格式：** 对每个改动过的文件跑 `prettier --check`，失败时 `--write` 后再查一遍：

```bash
git diff --name-only --diff-filter=d origin/main... | xargs pnpm exec prettier --check --ignore-unknown
```

**4. 静态 Storybook（改了导航、故事 id 或标签时）：**

```bash
pnpm --filter wow-storybook build
```

`build` 包含静态索引检查（`scripts/verify-storybook.mjs`）：故事与 `shared/` 里的每个 `./?path=` 链接（含宿主导航 `AppShell` 各项的 `story`）都在索引里，以及回归标签。导览（`Intro.mdx`）里的每个链接也在索引里，且 `/docs/` 链接落在文档页、`/story/` 链接落在故事上；索引的第一项是导览。

`scripts/verify-storybook-browser.mjs` 在独立的无头 Chrome 里检查：View Engine 首页（`Home.stories.tsx` 的「运营日报」）渲染出仪表盘；宿主导航（`stories/shared/AppShell.tsx`）的每个链接都落在 `index.json` 里的故事上、在顶层窗口打开，每个离线场景都标出自己的链接，点击会让整个 Storybook 换到目标场景；窄屏不横向滚动；暗色模式到达宿主页面；每个文档页都渲染且「独立场景」链接有效，导览这类独立文档页的每个链接都落在索引里对的那一类页上。连真实后端的故事（没有 `test` 标签）只检查存在，不打开。

先运行 `pnpm --filter wow-storybook storybook`，再在 `typescript/storybook` 里运行：

```bash
node scripts/verify-storybook-browser.mjs
```

也可检查刚构建的 `storybook-static`，把服务地址传给脚本。用 `vite preview` 提供静态文件——Python 的 `http.server` 在并发加载模块时会重置连接，预览偶尔起不来：

```bash
pnpm exec vite preview --outDir storybook-static --host 127.0.0.1 --port 6007 --strictPort
```

```bash
node scripts/verify-storybook-browser.mjs http://127.0.0.1:6007
```

移动故事时同步检查首页、导览（`Intro.mdx`）、宿主导航（`AppShell.tsx`）、验证脚本、测试中的地址，以及文档站里指向故事的链接（`documentation/docs/**/typescript/*.md`，文档站的 `storybook-links` 测试按 `index.json` 检查它们）。

## 截图基线

主题一览（「能力/主题与预设/主题一览」，每套预设一个故事，亮暗各一条带、每条三种视图）的每一块，加上三块关键屏——首页的运营日报、分析工作台、工作台里的运营日报——有截图基线（[ui/theme.md「质量门」](../wow-view-engine/docs/design/ui/theme.md#质量门)）；主题的角色（「能力/主题与预设/角色/回归」）另有四张——菜单的高亮项、提示框、对话框背后的遮罩与 2px 的焦点轮廓，别的截图里没有这几块面（[ui/theme.md「角色：引擎自己的面」](../wow-view-engine/docs/design/ui/theme.md#角色引擎自己的面)）；嵌入的视图另有一张——存下的分析不成形时，嵌入处只有那一条拒收（「组件状态/EmbeddedView/回归」，#9145）。`baselines/<故事文件>/<名字>-chromium.png`，共 32 张（4 套 × 2 种明暗 × 3 种视图，加 3 张关键屏、4 张角色与 1 张拒收；S4 删掉 `brand` 预设时它的 6 张随故事删掉）。

- **在哪截**：只在 Playwright 自己的 Linux 容器里（`mcr.microsoft.com/playwright:v<playwright 的版本>-noble`，`scripts/linux-browser.mjs` 起一个 `run-server`，Vitest 在本机、浏览器在容器里，经 `STORYBOOK_BROWSER_WS` 连过去）。字体、ICU 与光栅化都是那个镜像的，所以本机、同事的机器与 CI 截出同一张图；本机自己的浏览器从不与基线比。
- **怎么定下来的**：`visual` 工程只在 `STORYBOOK_BROWSER_WS` 设了时存在，只跑带 `visual` 标签的故事，视口 1280×900、`reducedMotion: 'reduce'`；图上的时间都读引擎的时钟，零售场景钉在 `RETAIL_NOW`，页面上没有读墙上时钟的字。比对是 pixelmatch，允许的不同像素为 0——同一个镜像两次截出的图逐像素相同，动了就是改了什么。
- **故事怎么截**：`matchScreenshot(element, name)`（`stories/view-engine/screenshot.ts`）。交互工程与 Storybook 自己的面板里它什么也不做，所以带基线的故事照样是交互测试。
- **比对**（要 Docker）：

```bash
pnpm --filter wow-storybook test:visual
```

- **有意改了样子时更新基线**：改动要改图时，在同一个 PR 里更新基线，并在 PR 里说哪几张变了、为什么。两种办法，出的图相同：
  - 本机：`pnpm --filter wow-storybook test:visual --update`，看过 `git diff --stat baselines/` 与图，再只 `git add` 这些 PNG；
  - CI：手动触发 `CI` 工作流（`gh workflow run ci.yml --ref <分支> -f update-screenshots=true`，手动触发会跑全部作业），下载产物 `storybook-screenshot-baselines`，看过再提交。
- **不一样时**：那张图第一次比对就失败（不重试、不拖到故事的 15 秒超时），实际图与差异图写在 `.vitest-attachments/<故事文件>/<名字>-{actual,diff}-chromium-<本机平台>.png`，失败信息里有三张图的路径。`.storybook/vitest.visual.ts` 因此交给 `expect.element` 的是定位器（`page.elementLocator`）而不是元素：给元素时 Vitest 4.1 不把这条断言当作「只比一次」，每 50ms 重截、重比、重写一遍，直到故事超时。CI 里 `visual` 作业把参考图、实际图与差异图作为产物 `storybook-screenshot-diffs` 上传。
- 不要在本机不经容器截图，也不要把 macOS 的截图当基线提交。

## CI

`.github/workflows/ci.yml` 的 Storybook 作业在改到故事、view-engine、wow-client 或 wow-react 时运行（范围由 `.github/scripts/ci-scope.mjs` 的 `storybook` 输出决定）：`build` 先构建这几个包，再跑上面第 2 步的 `typecheck`、`lint` 和第 4 步的 `build`；`interactions` 把 `test` 拆成四片在 Chromium 里并行（Playwright 浏览器按 `playwright` 的版本缓存）；`visual` 在 Linux 容器里比对截图基线（上一节）。`ci-gate` 是合并信号，四者都要过。

浏览器工程一次只跑一个文件，一片的时长就是它那些文件时长之和。所以 `--shard` 不按路径哈希分，而由 `scripts/shard-sequencer.mjs` 按 `test-durations.json` 里测得的时长分成几片等长的（没测过的新文件按中位数算）。时长过时只会让几片不那么均匀，不会漏跑或重跑文件。某一片明显变长时，用 CI 的报告刷新：每片把 JSON 报告上传为 `storybook-durations-<n>`，

```bash
tmp=$(mktemp -d)
gh run download <run-id> -p 'storybook-durations-*' -D "$tmp"
node scripts/test-durations.mjs "$tmp"/*/*.json
```

`.github/workflows/typescript-storybook-browsers.yml` 每晚（UTC 18:00）和手动触发时在 Firefox 与 WebKit 里跑同样的交互测试（只跑 `storybook` 工程，Firefox 两片、WebKit 四片（在 macOS 上），同样按测得的时长分片，`STORYBOOK_BROWSERS` 选浏览器）。单个故事的时限在这里是 60 秒（`STORYBOOK_TEST_TIMEOUT`，`vitest.config.ts` 读它），拉取请求与本地仍是 15 秒：这两条腿的 CI 机器跑同一个故事比 Mac 慢 3～15 倍，15 秒量的是机器而不是故事；故事本身错了，照样在断言上失败。它不在拉取请求上运行，不是合并信号，发布准入也不读它；失败说明是某个浏览器特有的问题，按 [`typescript/AGENTS.md`](../AGENTS.md#flaky-tests) 的「Flaky Tests」处理，不重试。本地复现：

```bash
PLAYWRIGHT_BROWSERS_PATH=$HOME/Library/Caches/ms-playwright-user pnpm --filter wow-storybook exec playwright install firefox webkit
STORYBOOK_BROWSERS=firefox PLAYWRIGHT_BROWSERS_PATH=$HOME/Library/Caches/ms-playwright-user pnpm --filter wow-storybook exec vitest run --project=storybook --maxWorkers=2
```

本机的 WebKit 是 macOS 版，CI 上是 Linux 版，字体、ICU 与合成方式都不同；Linux 上才出的问题，用截图基线的同一个容器复现：`node scripts/linux-browser.mjs -- <命令>` 在 Docker 里起 Playwright 的 Linux 浏览器（`mcr.microsoft.com/playwright:v<版本>-noble` 的 `run-server`，默认限 2 个 CPU，`LINUX_BROWSER_CPUS` 可改），命令跑完就删掉容器；`vitest.config.ts` 见到它设的 `STORYBOOK_BROWSER_WS` 就经 `connectOptions` 连过去，例如：

```bash
STORYBOOK_BROWSERS=webkit node scripts/linux-browser.mjs -- pnpm exec vitest run --project=storybook --maxWorkers=2 stories/view-engine/ThemeGallery.stories.tsx
```

三种浏览器下故事要量的是同一件事，几条写法因此是约定：

- **拖动用浏览器自己的鼠标**（`pointerDrag.ts`）。`@dnd-kit/dom` 开始拖动时捕获这根指针（`setPointerCapture`），浏览器只捕获它认识的指针：`user-event` 的鼠标编号是 1，这是 Chromium 与 WebKit 的鼠标，Firefox 的鼠标是 0、而且要真鼠标动过才存在，所以合成的拖动在 Firefox 第一步就被取消——人拖是好的。测试运行器里，`.storybook/realMouse.ts` 经 Playwright 驱动真鼠标（`vitest.config.ts` 的 `commands`，`vitest.setup.ts` 交给故事），拖完把鼠标移出故事，免得停在上面的鼠标把下一个布局悬停出来；Storybook 自己的面板里没有运行器，退回 `user-event`（只在 Chromium 与 WebKit 里成立）。
- **量字按字本身**（`chartDom.ts` 的 `typeBox`、`flatLine`）：SVG 文字的 `getBoundingClientRect` 是字体的行高，Firefox 取 CJK 回退字体的度量、还把描边（数值标签的白边）算进去，同一个 12px 的刻度在三种浏览器里高 15～20px。两段字隔多远、碰没碰，按 `getBBox` 取的字行缩到一个 em、再经文字自己的变换放到屏幕上量。
- **等画完再数标记**：先 `chartsDrawn`（图表写 `data-drawn`），再数柱、扇区。标记出现前要走完查询、按需加载图表库与第一次绘制，冷启动在慢 runner 上超过 `waitFor` 的 1 秒。
- **量颜色等过渡走完**（`contrast.ts` 的 `colorsSettled`）：控件带 `transition-colors`，换主题、摘掉预设时颜色 150ms 才到；WebKit 的 `getComputedStyle` 会解析整份文档，于是量到半路的颜色。
- **合成滚轮给出 `wheelDelta`**：图表库按旧的 `wheelDelta` 读滚轮，Chromium 合成事件时照抄 `deltaY` 的符号，Firefox 与 WebKit 按真滚轮取反；故事发出往上滚（`deltaY` 为负，触控板双指张开就是这样）并写明 `wheelDeltaY`，三种浏览器读到同一个方向。
- **日期的写法取平台的**：macOS 的 ICU 在「星期二」前加空格，浏览器自带的 ICU 不加；断言日期与星期本身，不断言空白。
- **一个文件的最后一个故事，在它的 frame 移除前卸载**（`vitest.setup.ts` 的 `afterAll`）。Storybook 在下一个故事开始时才卸载上一个，文件的最后一个故事没有「下一个」，Vitest 移除这个文件的 iframe 时它还挂着。这时故事里开着的浮层（提示、弹出层、菜单；键盘焦点停在带提示的按钮上就算）会把整个 iframe 留住：Base UI 用 Floating UI 的 `autoUpdate` 定位浮层，它在每个能滚动的祖先上听 `scroll` 与 `resize`，同源 iframe 之外的页面的 `window` 与 `visualViewport` 也算，浮层关闭或卸载时才取下。一次运行的所有文件画在同一个渲染进程里，留住的 iframe 把它撑到崩溃，表现为没有任何测试失败的「Browser connection was closed while running tests」（#6075）。故事不必为此在结尾关掉浮层。卸载靠的是 Storybook 的做法而不是它给的接口（加载一个什么都不画的故事，它就先把上一个卸掉），所以同一个 `afterAll` 接着数一遍：页面自己的 `window` 与 `visualViewport` 上的监听器（`.storybook/pageListeners.ts`，经调试协议读，只有 Chromium 有），文件结束时比开始时多，这个文件就失败。
