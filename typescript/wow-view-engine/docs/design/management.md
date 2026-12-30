# 视图管理与持久化

视图管理覆盖实例生命周期、系统／共享／个人三种范围、列表与个人偏好、许可、冲突与未知结果、离开保护。它全部由 `ViewEngine` 的命令实现，默认 UI 与自定义组合走同一条路径，不存在第二套写入逻辑。

## 实例生命周期

| 命令                                             | store 调用                                                         | 前置检查                                                                                                                                                                                                                                         | 成功后                                                                                                                                                                                                                                                                                                                                                |
| ------------------------------------------------ | ------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `create(definitionId, { title, scope, config })` | 无                                                                 | 定义存在；标题非空；`scope` 对应的创建许可                                                                                                                                                                                                       | 返回 `saved = null` 的 runtime 并立即执行；不进入列表                                                                                                                                                                                                                                                                                                 |
| `save(runtime)`，`saved = null`                  | `store.create({ definitionId, title, scope, config: draft }, ctx)` | `issues` 无 error；按 `runtime.scope` 检查 `createPersonal` 或 `createShared`                                                                                                                                                                    | `runtime.markSaved(instance)`；列表刷新                                                                                                                                                                                                                                                                                                               |
| `save(runtime)`，`saved != null`                 | `store.save(id, draft, saved.revision, ctx)`                       | 无 error；`saved.scope != 'system'`；`permissions.instance(id).save`                                                                                                                                                                             | 发起保存的 runtime `markSaved(instance)`，`dirty = false`；其余打开该实例的 runtime 只推进基线（`moveBaseline`；基线与这次写入无关的不动，见下文 `follows`），各自的 `dirty` 按 draft 重算，未结清的写入状态保留给自己的恢复动作                                                                                                                      |
| `saveAs(runtime, { title, scope })`              | `store.create(draftAsNew, ctx)`                                    | 无 error；标题非空；对应 scope 的创建许可（`system` 问 `editSystem`，D81）                                                                                                                                                                       | 返回新实例并刷新列表；源 runtime 的 `saved` 与 `draft` 都不变；不自动打开，UI 提供"打开"                                                                                                                                                                                                                                                              |
| `rename(id, title)`                              | `store.rename(id, title, revision, ctx)`                           | `permissions.instance(id).rename`；标题非空                                                                                                                                                                                                      | 以返回的实例整体推进**每一个**打开该实例的 runtime 的 `saved`（含新 `revision`）并刷新列表摘要；`draft` 不受影响，其他 runtime 未结清的写入状态也不受影响                                                                                                                                                                                             |
| `changeAudience(id, audience)`                   | `store.changeAudience(id, audience, revision, ctx)`                | store 有这个方法；非系统视图；`permissions.instance(id).changeAudience`（缺省允许）且去往受众的创建许可                                                                                                                                          | 与改名相同：以返回的实例推进每一个打开该实例的 runtime 的 `saved`（`scope` 随之变），`draft` 不受影响；列表刷新，视图落到另一组；受众没变时原样答回、不写                                                                                                                                                                                             |
| `addToDashboard(boardId, instanceId)`            | `store.save(boardId, config, revision, ctx)`                       | 是看板；这块看板的保存许可；本页打开着它时没有未保存的修改（`view.addToDashboard.unsaved`）；面板数没到上限（`view.addToDashboard.full`）；系统看板还要每块面板只引用系统视图（`dashboard.system.non-system-panels`，按看板自己的范围问，#8071） | 看板的一次就地保存：把视图作为一块面板加在第一个标签页的第一个空位、按这种视图的起始大小（`addPanel`）；落地后（首次或重试恢复，`runtime/writeEffects.ts`）本页打开着的看板：写出去期间没改动的采用落地的那份；期间读者改了的，基线移到落地的修订，加上的面板按 `addPanel` 的摆放规则、以保存时的 id 带到它的草稿上，读者的改动都留着（#5447，R2-98） |
| `delete(id)`                                     | `store.delete(id, revision, ctx)`                                  | `permissions.instance(id).delete`                                                                                                                                                                                                                | 打开该实例的每一个 runtime 都 `dispose`；列表刷新；偏好不改写，见[列表、偏好与默认视图](#列表偏好与默认视图)                                                                                                                                                                                                                                          |
| `open(instanceId)`                               | 代码声明的系统视图直接取自定义；其余 `store.get(id)`               | 实例可读                                                                                                                                                                                                                                         | 校验后建立 runtime；配置合法则立即 `apply()`                                                                                                                                                                                                                                                                                                          |

**保存的是跑过的配置**（D94，走查 F2；`runtime/commandChecks.ts` 的 `savableState`）：`save` 与 `saveAs` 写之前，草稿里还在等应用的部分先应用；应用过但失败了的再问一次（应用失败之后已经没有东西在「等」，第二次按保存不能把第一次被拒的写下去）；正在路上的查询等它回来。源答了才写；查询以失败告终就不写，命令以 `view.save.not-applied` 拒绝，草稿原样留着，失败照常显示在结果上。代价：源不通的时候，连只改了展示的视图也存不了，要等它回来。**写下去的是被答复的那一份**：等查询的时候草稿又变了（等的时候又敲了一个条件），那一部分又在等，就再跑一轮，直到要写的草稿就是源答过的那一份；最多三轮（`APPLY_ROUNDS`），三轮后还在变就不保存，同一个 `view.save.not-applied`——追着一份正在改的草稿，没有哪一刻可以写。**等的时候视图被关掉**（切走、工作台卸载）：保存以 `view.runtime.not-owned` 拒绝收场，不会留着一个永远不回来的 promise 让按钮一直转。**等的时候换了调用者**：以 `view.write.caller-changed` 拒绝，视图同时被关掉也是这一句，草稿不再替后一位跑一轮（见 test/forgetCaller.test.ts「a command that has sent nothing when the caller changes」）。原来写的是草稿本身，一个视图于是能带着作者从没见过结果的条件或排序存下去，下次打开就落在那些行上。没有东西在等、屏幕上有答案的草稿不多问源一次；带 error 的草稿 `apply` 本来就不跑，仍由 `view.config.invalid` 拒绝；看板不在此列（面板各自执行）。默认 UI 的保存按钮在有改动等着时写「应用并保存」（`SaveCommandState.applies`），按下去做的不比它说的多。（见 test/saveAppliesFirst.test.ts）

**保存的是配置，不是浏览状态。** `ViewInstance.config` 只含 `ViewConfig`；选择、页码、游标、结果一律不保存。重开恢复配置，并从第一页重新执行。切换 Record 或 Analysis 的布局只是一次 `edit({ layout })`，切换图型只是一次 `edit({ chart: { type } })`，各套设置都在配置中，因此切换可逆且随视图一起保存。

首次保存与另存都是 `store.create`，区别只在源 runtime 的处理：首次保存把当前 runtime 绑定到新实例，另存不改变源 runtime。改名、改受众与删除不携带配置，因此不要求当前草稿合法。

## 范围与许可

`scope` 有三个值，回答"谁配置、谁看见、谁能改"：

| scope      | 谁配置                                 | 谁看见           | 普通用户能做什么                                                                                    | 来源                                                        |
| ---------- | -------------------------------------- | ---------------- | --------------------------------------------------------------------------------------------------- | ----------------------------------------------------------- |
| `system`   | 开发或运维；是定义的基础视图与常用视图 | 该定义的所有用户 | 打开、设为默认、排序、另存；不能改名、覆盖、删除（store 存着的、宿主给了 `editSystem` 的除外，D81） | 代码：`definition.views`；或服务端以 `scope: 'system'` 返回 |
| `shared`   | 有共享许可的业务用户                   | 该定义的所有用户 | 依许可决定能否覆盖、改名、删除；总可另存                                                            | `ViewStore`                                                 |
| `personal` | 任何用户                               | 仅本人           | 全部                                                                                                | `ViewStore`                                                 |

这三个值是**两件事的合法组合**：这个视图给谁看（受众：`personal` 或 `shared`），以及它是不是用户配置的。系统视图一定是共享视图，"个人的系统视图"不存在——把两件事合成一个值，正是为了让这句话无法写出来，而不是拆成两个字段再补一条要靠校验守住的不变式。模型给出两个具名派生：`audienceOf(scope)` 回答受众（`system` 答 `shared`），`isSystemScope(scope)` 回答出处。Dashboard 的引用约束、创建许可、只读判断与侧栏分组都走这两个派生，不各自比较字符串——散落在各处的 `scope !== 'personal'` 是同一条规则被重写了一遍，改的时候没人知道它们是一回事。创建类的入参因此是 `ViewAudience` 而不是 `Exclude<ViewScope, 'system'>`：用户只能为受众创建。

系统视图有两种来源，Engine 对它们一视同仁。**代码声明**放在 `definition.views`，随应用部署，`revision` 固定为 `'code'`，打开时不经过 store；这是"定义是代码"的自然延伸，适合每个业务对象的默认列表与常用视角。**服务端配置**由运维通过业务系统的管理入口写入，`list()` 以 `scope: 'system'` 返回；引擎不提供这条管理入口。两种来源在列表中合并，代码声明者在前。

放进看板的可以是存着的视图，也可以是代码声明的 `system:` 视图，后者从定义读，不问 store。Dashboard 的范围受其引用约束：`shared` Dashboard 只能引用 `shared` 或 `system` 的 Record／Analysis 实例，`system` Dashboard 只能引用 `system` 实例（D81），`validateDashboard` 在保存与另存时按目标范围检查；写进系统范围的配置（发布、另存为系统、首次保存、就地保存系统看板、放进一块系统看板，以及它们冲突后的覆盖写）在派发前由写入账本拒绝引用了非系统视图的看板，并点出那几块面板（`dashboard.system.non-system-panels`）：就地保存按所写那份实例自己的范围问，不按写入经过的 runtime——放进仪表盘不经过任何 runtime；派发时没给范围的保存按系统看板问，规则不因缺了范围而跳过。面板按它自己的标题命名（空的或不是字符串的标题不算），没有就按它显示的视图命名——代码声明的视图从它的定义读标题——那份视图读不出名字（定义已不再声明的视图、不是字符串的引用）时按面板在阅读顺序里的 1-based 位置（与看板上的 `panelName` 一致，如「面板 1」／"Panel 1"，#8071、#8150；见 test/systemBoardWrites.test.ts「放进仪表盘 into a stored system board asks the system-board rule (#8071)」「the system-board rule names each panel by its own view (#8071)」），见 [kernels.md#dashboard-内核的规则](kernels.md#dashboard-内核的规则)。

系统视图对普通用户只读：`save`、`rename`、`delete` 在派发前被 Engine 拒绝，UI 不显示对应动作，只显示"另存"。运维修改代码声明的系统视图就是一次发版；修改服务端配置的系统视图走业务系统的管理入口。

**存着的系统视图**（[D81](decisions.md)）：服务端配置之外，store 也可以**存**系统视图——摘要与实例带 `stored: true`，由 store 标，引擎从不发送它。宿主给了 `editSystem` 的用户（管理员）对它照共享视图那样保存、改名、删除（仍问 `instance(id)` 的答复），改受众永远不行；**`editSystem` 缺省为 false**，与别的许可「沉默即允许」相反——系统视图到达每一个用户，只有宿主明说才开；store 不实现 `permissions` 时引擎按「沉默即允许」放开别的每一项，唯独不放开它。代码声明的（`system:` 开头的 id）与服务端配置的（没有 `stored`）照旧只读，给了 `editSystem` 也一样。新建系统视图是 `store.create({ scope: 'system', … })`：管理器行上的「发布为系统视图」（`engine.publishAsSystem(id)`，**复制**——源视图的标题与已保存的配置，源视图不动）与另存为里的「系统」受众。判定仍只有一处：`instanceAbilities` 与 `mayCreate`（`runtime/permissions.ts`），守卫与管理器、保存命令问的是同一个函数；`instance(id)` 三项都不给时它仍是 `readOnly`，锁与悬停句只读这一个字段。不能编辑的存着的系统视图，锁的悬停句是「所有人都看得到；只有获准的人能修改」（`label.scope.system-stored`），不再说「随定义提供」。网关拒绝一次系统范围的创建（`FORBIDDEN`）时，结局说「你没有发布系统视图的权限，请联系管理员。」（`view.publish.forbidden`），而不是「你不能写这个视图」。已经是系统视图的不能再发布（`view.system.read-only`）。谁能写由网关决定（CoSec），前端的许可只决定按钮。

谁能创建与修改共享视图由业务服务决定，前端只消费应用已取得的许可结果：

```ts
export interface ViewPermissions {
  createPersonal: boolean;
  createShared: boolean;
  reorder: boolean;
  setDefault: boolean;
  editSystem?: boolean; // 缺省读作 false（D81）：编辑存着的系统视图、新建系统视图
  editDatasetWording?: boolean; // 缺省读作 false（D91）：在管理器的「措辞」页签改数据集的措辞
  instance(id: string): {
    save: boolean;
    rename: boolean;
    delete: boolean;
    changeAudience?: boolean; // 缺省读作允许
  };
}
```

**就地改受众**（设为共享／设为个人，[D18](decisions.md) 第 10 条，[view-store-backend.md](view-store-backend.md) 6.1）：`ViewStore.changeAudience` 是端口上唯一可选的写入方法——没有它的 store，Engine 以 `view.changeAudience.unsupported` 拒绝命令，`engine.permissions` 把每个实例的 `changeAudience` 答成 `false`，管理器里就没有这颗按钮（D4）。有它时，一次改受众要过两道许可：实例的 `changeAudience`（沉默不是拒绝，与其余几项同一读法），以及**去往那个受众的创建许可**——设为共享问 `createShared`，设为个人问 `createPersonal`：共享就是把视图摆到所有人面前，这正是 `createShared` 守的事，与视图当初怎么来的无关。两道都在 `instanceAbilities` 里一处读出，守卫与管理器的按钮问的是同一个答案。id 不变，所以显示它的仪表盘不断。仪表盘的引用约束（上一段）在两个方向上的落点不同：**把被共享仪表盘显示着的视图改成个人**由 store 拒绝（`INVALID`，`boards` 带上那几块看板的标题）——只有 store 看得见所有定义下的所有看板；Engine 把它记为 `rejected`，句子是引擎自己的 `view.changeAudience.invalid.shared-boards`（`{boards}` 是那些标题，以键写的标题在显示处说成话，D2）；store 没给 `boards` 时退回 `view.changeAudience.invalid` 带上 store 的理由。**把显示着个人视图的仪表盘设为共享**不拒绝，与共享看板的保存一致（D22 B）：面板对别的读者是空的，打开着的看板随受众重新准入，面板上出 `dashboard.panel.scope-too-narrow` 的 warning，「复制为共享视图并替换…」照常可用。删除一个被共享看板显示的视图仍然允许（那块面板只坏自己）。

**数据集的措辞**（[D91](decisions.md)）：数据集由带措辞存储的目录登记（`DatasetCatalog.wordings`）、且宿主给了 `editDatasetWording` 时，管理器分「视图」「措辞」两个页签；措辞页改数据集的标题、记录的叫法、字段的名称、次序与显示，保存即按版本整份写入并重新登记这个数据集，之后打开的视图读新词。没有别的可管时，有这一页也足以打开管理器。

`store.permissions(definitionId)` 同步返回；缺省全部允许（`editSystem` 与 `editDatasetWording` 除外）。Engine 在每个命令派发前检查一次，并通过 `useSaveCommands().can` 暴露给 UI 决定按钮可用性。对无权修改的共享视图，用户仍可 `saveAs` 到个人范围。服务端返回 `FORBIDDEN` 时以 Issue 呈现，不伪装成配置错误。不建设角色模型，不在前端做授权推导。

## 列表、偏好与默认视图

列表、偏好、许可三者独立加载，各自有 loading 与 error，互不阻塞：列表失败不影响已打开的视图，偏好失败只使排序与默认退回服务端顺序。列表项只是摘要，不为其建立 runtime。`engine.list()` 把代码声明的系统视图与 `store.list()` 的结果合并，答的是 `ViewListing { items, failed }`：store 抛错时**不再整个拒绝**，`items` 里仍是代码声明的系统视图，`failed` 是那次失败的 Issue（宿主经 `environment.onError` 收到一次 `store` 失败，[D40](decisions.md#d40-失败交给宿主的一个钩子environmentonerror2026-09-25)），这保证每个定义至少有一个可打开的视图（F-05，2026-09-21）。`useViewList` 再守一层：**重读失败不清屏**——上一份答案（含已存视图）留在屏幕上，`error` 说明原因；从前一次失败的重读把列表清空，默认视图随之变 null，骑在默认上的工作台关掉 runtime，未保存的草稿不经离开守卫就没了。侧栏把原因说在缺的那几行该在的地方：列表为空时空态写 Issue 的句子加「重新加载列表」，还有系统视图时在它们上方一行 `status` 语气的提示（`data-slot="view-list-failed"`）加同一颗按钮；偏好加载失败以 warning 进标题栏下的状态行（排序与默认退回服务端顺序，屏幕仍可用），定义准入的 `definitionIssues` 也进状态行（error 进错误条、warning 进提示条）——此前它们只报给 `onIssue`，屏幕上一个字没有。打开的是定义声明的看板时（`WorkbenchController.declaredAt` 是它在 `views` 里的位置），它自己面板的 error 看板已经按名字报过，定义那一份不再列（[ui/README.md](ui/README.md) 的错误条）。（见 test/engine.test.ts「keeps the declared views when the store cannot list」、test/useViewList.test.tsx「keeps the previous list when a reload fails」、test/viewList.test.tsx、test/listFailure.test.tsx）

```ts
export interface ViewPreferences {
  order: string[]; // 显式排序的实例 id
  defaultInstanceId: string | null;
  autoRun?: boolean; // 改了就跑：分析视图的问题一变就自己再跑；没说过就是开着
  lastTabs?: Record<string, string>; // 仪表盘（按实例 id）上次看的标签页（D22 E）
  revision: string;
}
```

- **侧栏呈现。** 侧栏是一条**灰底的导航列**（D12）：底色与右侧的细线由它自己画（`bg-sidebar` / `text-sidebar-foreground` / `border-sidebar-border`，五个 `--sidebar*` token 在 `styles.css` 明暗两套里各有一份，照例 defer 到 `--fve-*`），外壳的侧栏列（`ui/workbench/Sidebar.tsx` 的 `SidebarColumn`）外面那个 `aside` 只负责宽度——一条边只画一次，从前那根 `Separator` 因此删掉。头部一行只有定义名与图标按钮：管理视图（`manager.can.anything` 时）与折叠，并**带一条细线**——这条线与工作区标题栏底下那条**落在同一条水平线上**：两栏各有一个头，两个头收在两个高度上就读成并排的两张页面。几何是抄的不是估的：`WorkbenchShell` 的 `main` 起手 `p-4`，`view-header-block`（`ui/workbench/TitleBar.tsx`）是一行 `min-h-10` 加 `pb-3` 加一条边，侧栏头因此是同样四个数、同样的次序（`px-3 pt-4 pb-3 border-b` 套一行 `min-h-10`），回归故事量两条线的 `bottom`。头部第三颗是 D12 的「新建视图」`+`（`label.view.new`），只在 `useWorkbench.canCreate` 时存在（D4）——定义有这一种视图、用户在某个受众可创建、工作台给了新视图的名字，三者缺一它就不在。同一条命令另有两处入口：工作区在没有任何视图可开时画的空态（`ui/workbench/NoViews.tsx`，标题、一句「新建一个，开始看数据」和一颗按钮——从前那里是一片白，读作页面坏了）与列表折起时切换器菜单里的一项；侧栏自己的空态只说那句话，不再放第三颗按钮，`+` 就在它上方四十像素处。**新视图的生命周期**（`react/useWorkbench.ts`，2026-09-21 落地，拍板 Ⅱ）：`create()` 经离开守卫，调 `engine.create(definitionId, { title, scope, config })`——标题是 `/ui` 从目录取的「新视图」（`label.view.new-title`，`WorkbenchOptions.newView.title`；`/react` 不带文案，宿主自己装配时要给一个），受众是用户能建的第一个（个人优先），配置是宿主给的模板（`DataWorkbenchProps.templates` 按种类、`DashboardWorkbenchProps.template`）或该种类的默认（`defaultRecordConfig`／`defaultAnalysisConfig`／`emptyDashboardConfig`，`react/workbench/newView.ts` 按种类挑，模板种类不对就当没给）。新视图的 runtime 由工作台自己拿着而不是按 id 打开：`opened` 直接就是它，`useOpenView` 这时开的是 `null`（原来开着的那个随之关闭），侧栏没有当前项，标题栏标「尚未保存」，编辑带默认展开（外壳本就对 `saved === null` 这样做）。**没改过的新视图切走时不问**：runtime 自己把 `saved === null` 记为 dirty（丢了就是全丢），但草稿仍是打开时那一份就没有用户的东西可丢，守卫读的是 `draft !== 打开时的 draft`；改过才问。**第一次保存是创建**：`SaveActions` 在 `commands.state.isNew` 时让主按钮打开另存那张表（`SaveAsDialog` 的 `intent: 'first'`——标题「保存视图」、说明「起个名字，并说明给谁看」、标题栏预填当前名字而不是「{title} 副本」、提交按钮写「保存」），走 `commands.saveAs`；存下的实例经 `onSaved` 按 id 打开、进列表，新视图的 runtime 随之关闭——与另存的副本一条路，焦点也同样落到新标题上。菜单里这时没有「另存为」：保存就是创建，再给一条创建同一视图的路是同一个问题问两遍。宿主通过 `instanceId` 路由时，新视图没有 id，所以 `onInstanceChange` 在它存下之前什么也不说；宿主此时推入别的 id 照走守卫。阶段 2「记录与分析同一列表切换」时 `+` 变成选种类，命令签名照此预留。（见 test/workbench.test.tsx「a view made from nothing」、test/newView.test.tsx、浏览器故事「Record 工作台/回归」的 `NewView`）列表按受众分两组，个人在前、共享在后，每组一个**看得见的分区标题**（我的视图／共享视图，`label.scope.group.*`）——受众图标随之去掉，字说过一遍就够；系统视图落在共享组里，行尾一把锁（`ui/kit/SystemMark.tsx`：`SYSTEM_ICON` 即 `LockIcon`，悬停说「随定义提供，不能改名或删除」`label.scope.system`，另附 `sr-only` 的「系统」`label.scope.tag.system`）——锁说的正是读者要知道的那件事：这条动不了；它与 ★ 同在行尾一组，默认的系统视图两者并排。切换器菜单用同一个 `SystemMark`、同一套种类图标，折起的列表与展开的读法一样；标题栏有地方，锁后面仍跟「系统」二字。锁因此不再是「个人」的图标：受众图标改为 `UserIcon`（个人）／`UsersIcon`（共享），一人对多人，一个图不在标题栏说「只有我」、在列表里说「改不了」（2026-09-23 视觉稿 v16，用户确认）。一个 data 定义同时承载记录与分析实例，所以每项以种类图标作前缀（记录／分析／仪表盘），种类由摘要的 `kind` 给出。默认视图在项末画一颗实心 ★（`text-primary fill-current`，另附一句 `sr-only` 的「默认」），读的是 `list.preferences?.defaultInstanceId`——与管理器那颗星同一份状态，两块屏幕因此说不出两种话；星只画不按，设默认是管理器的事，一行点下去有两种含义就是两种含义。管理器里是同样的记号（2026-09-23 用户走查：「视图管理中的系统标签还没有跟外部统一」）：系统视图行尾是 `SystemMark` 的锁，不再是一枚「系统」徽章；默认视图就是那颗按下的星（`aria-pressed`），能设默认时星本身是按钮，不能设时画侧栏那颗实心星加 `sr-only`「默认」，不再在星旁边另挂一枚「默认」徽章。当前项是**工作区的白底浮在灰列上：一圈 `border` 细边（vendored 按钮本有的透明边上色）+ `shadow-xs` + 中等字重**——从前是左侧 2px `primary` 条，inset 阴影随圆角弯成「(」，边没有端点可弯（2026-09-23，v16 视觉稿用户确认「白底 + 细环」），悬停是这条列自己的另一档灰（`hover:bg-sidebar-accent`，盖掉 ghost 的 `muted`——在这块底色上 `muted` 就是底色）；这几档颜色住在 `ui/kit/variants.tsx` 的 `SidebarItem` 里（D16-8：vendored `Button` 不动，调用处只说这一项是不是当前项）：从前四个状态共用一档 3% 灰，当前项与悬停项同色，列表根本没有「你在这里」；浮起的一张白片是**另一种**记号，主题怎么调也并不进旁边那块填充。侧栏标题取自 `definition.title`，由工作台传入并作 `nav` 的可访问名。工作台只列出自己所画的那一种：`useViewList(engine, definitionId, { kind })` 先按 `kind` 过滤，再排序、再解析默认视图，因此 Record 工作台的侧栏与默认视图里不会出现分析实例，反之亦然（仪表盘定义只承载仪表盘，不必过滤）；宿主若显式指定了另一种的 `instanceId`，工作台以 `view.open.wrong-kind` 按「打不开」呈现，而不是留下一张空白正文。
- **行内动作的版式。** 一行的两件职责分在两头：**这个视图排在哪儿**是行首的拖动手柄（`ui/kit/DragHandle.tsx`，与列设置、排序编辑器同一个组件——`GripVerticalIcon`、方向键、点一下弹出的「移到…」菜单与拖动途中静音都在那一份里；这里只给它名字 `label.manage.drag`「Reorder {title}」、行尾那几格用的 `icon-sm` 尺寸与禁用的理由），**这个视图要怎么处置**（设为默认／改名／设为共享或设为个人／删除）是行尾一个 `ButtonGroup`——把它们塞进同一个组只会把两种职责焊得更紧，[版式](ui/README.md#版式三块一套间距一种选项控件)那条说的是「**同一职责下**的几个动作」。按钮按许可**存在或不存在**而不是置灰（D4），各行因此带着不同的动作；要让同一个动作在每一行落在同一个横坐标，动作簇**左对齐在一个定宽槽位**里（宽度＝四个 `icon-sm` 按钮，112px——改受众那一格进来之后；格数在 `ACTION_CELLS` 一处写；能发布系统视图的用户是五格，`ACTION_CELLS_PUBLISHING`，D81），而不是把缺席的动作画成禁用按钮来凑满——右对齐的散按钮曾让系统行的那几枚图标正坐在别的行另一个动作的位置上。手柄是列表级许可（`can.reorder`），所以要么每一行都有、要么一行都没有，各行因此照样对齐。改名进行中的确认／取消占同一个槽位，手柄在改名与写入在途时禁用（这是「此刻正忙」而不是许可，所以是置灰而不是缺席）。**对话框打开时焦点给标题**（`initialFocus`）：落在第一个可聚焦元素上就是落在一次写入上——先是星星，手柄领头之后就是手柄——而标题才是读者开始读的地方。（见 test/viewManagerUi.test.tsx「ViewManager rows」与 stories/view-engine/RecordWorkbenchViews.test.stories.tsx 的 `ManageViews`）
- **设为共享／设为个人。** 改受众那一格的按钮按**去往的受众**命名与画图：个人行是「设为共享」（`label.manage.share`，`UsersIcon`），共享行是「设为个人」（`label.manage.make-personal`，`UserIcon`）——与侧栏、标题栏给这两个受众的图标同一套，按钮说的是去哪儿而不是现在在哪儿；系统视图、store 没有这个方法、许可不给时这一格不存在（D4）。落地之后（不是之前：被拒的那次留在原行、结局写在行下）对话框用自己的播报区说一次「{title} 已设为共享／已设为个人」（`label.manage.shared`／`made-personal`，与拖动落位同一个 `view-manager-announcement`，现在不论能否排序都在），列表刷新，这一行画到另一组下——侧栏也一样（`ViewChange` 的 `changeAudience` 让 `useViewList` 重读）。按下的那颗按钮随旧行一起离开了文档，所以**焦点跟着行走**：新组里这一行的改受众按钮（此刻说的是回去的路）；回去的路不归这位用户（没有对应的创建许可）时交给对话框标题。（见 test/manageAudience.test.tsx、浏览器故事 `ShareViewInPlace`）
- **改名的键盘与关掉对话框之后的焦点。** 行内改名的输入框是各处共用的 `RenameInput`（[ui/README.md「就地改名只有一个框」](ui/README.md)），自己接住两个键：Enter 走 ✓ 那一条路（同样 trim、同样拒绝空名；写入在途时两者都等着），Escape 取消改名并 `stopPropagation()`——管理器是个对话框，它的 dismiss 挂在 `document` 上，让 Escape 冒上去就等于一个键撤销两件事，只有一件是用户要的；离开这个框（点别处、Tab 走，移到框里的 ✓／✕ 不算）与面板标题、标签页一样保留所打的名字；与原名相同不算改名，不写 store、不花 revision；而删除确认关掉之后焦点交给管理器标题（`DialogTitle`，`tabIndex={-1}`），因为确认它的那个按钮所在的行可能已经被这次删除删掉了，焦点还给一个离开了文档的元素就是还给 `<body>`——那份确认本身是一个 `AlertDialog`（`ui/manage/DeleteDialog.tsx`），点管理器上别处关不掉它，只能在「保留」与「删除」之间选一个；另存创建视图之后焦点交给新视图的标题 `h2`（`data-slot="view-title"`），由 `WorkbenchShell` 持着 ref 与一个意图，等新 runtime 打开、标题画出来的那一帧再花掉——落地那一刻旧 runtime 正被释放，标题栏整个不在。（见 test/viewManagerUi.test.tsx、test/saveActions.test.tsx）
- **排序。** 工作台展示顺序为 `order` 中出现且仍存在于列表的 id，按 `order` 排列；其余按服务端返回顺序追加。`reorder(ids)` 提交**整个定义的完整顺序**与偏好 `revision`——store 一个定义只存一份 `order`。工作台按 `kind` 过滤之后只看得见其中一种，所以 `useViewList` 另交出 `all`：与 `items` 同序、未经 `kind` 过滤的全部摘要。
  - **用拖的，不是一格一格点。** 顺序由行首的手柄拖出来，用的是列设置那同一套（`@dnd-kit/react` + `@dnd-kit/dom`，`OptimisticSortingPlugin` 关掉——它会在指针移动时就改 DOM，落下那一刻读到的下标正好是过期的）。**键盘等价物在同一枚手柄上**：方向键上下各移一位，空格拿起、方向键移动、再按空格放下、Esc 取消（库的键盘传感器），读屏措辞全走目录（`label.manage.instructions`／`picked`／`cancelled`，落位由对话框自己播报一次 `label.manage.moved`，落库之后才说——没落地的移动不该说它去了哪儿）。系统视图和别的行一样能拖：排序是用户自己的偏好，不是对那个视图的写入。
  - **拖动只在同一受众组内生效。** 个人与共享各是一个 sortable group，另一组的行根本不是放置目标；两边的列表都把个人画在共享之上，跨组落下只会写一次偏好、花一个 revision，而屏幕上什么都没动。这一条是 `ui/manage/drag.ts` 的 `managerDrop` 加在共用守卫之上的那一层：「算不算一次放下」（没取消、两端都在、不是落回原处）是三处共用的 `ui/kit/dragDrop.ts` 的 `dropped()`，受众相同才是管理器自己要问的。
  - **落下提交整份顺序。** 控制器的命令是 `moveTo(id, index)`，`index` 按**该行自己那一组、用户看得见的那几行**计数（拖动读放置目标那一行的位置，方向键读自己的位置加一），然后在 `all` 的完整顺序里把这一组占的那几个位置按移动后的组序重写——没参与的 id（别的种类、另一受众）原地不动；否则记录工作台调一次序，就会把所有分析实例从 `order` 里抹掉。
  - **失败不悄悄回滚。** 屏幕在落库之前本来就没动（乐观插件关着，列表等落地后的 reload 才追上），所以被拒的那一次没有什么要回滚的——它照 [冲突与未知结果](#冲突与未知结果) 那条路在列表那一行（`PREFERENCES_KEY`）报出来，顺序仍是库里存的那一份。
  - 乐观顺序同时记住提交的完整顺序与移动后的可见顺序，连动两次才不会拿前一次的下标去配另一份列表——所以位置要在**下手那一刻**问（`manager.placeOf(id)`），而不是从这一次渲染上读：排队中还没落地的那一次移动，屏幕上还看不见。
- **默认视图。** `setDefault(id | null)` 只改 `defaultInstanceId`。有效默认值的解析规则：显式指定的 `instanceId` 优先；否则 `defaultInstanceId` 存在于列表则用它；否则取排序后的第一项，通常就是第一个系统视图；列表为空时工作区显示空态并提供新建（见上）。
- **改了就跑（`autoRun`）。** `setAutoRun(definitionId, on)` 与排序、默认视图同住这一份偏好里，写法也一样（`PreferenceCache` 读当前那份、只换这一个成员、带 revision 写回），**不问许可**：它改的是这个用户自己的屏幕，别人看不见也不受影响，而许可回答的是"谁能改别人看得见的东西"。**没说过就是开着**（`autoRun ?? true`）——读答案本来就是分析师来这儿的目的，一个默认关着的开关等于把这件事藏起来；成员因此是可选的，一份从来没写过偏好的定义不必先被写一次才有正常行为。它按**定义**存而不是按视图存：它是"我看这类数据时的习惯"，不是这个视图的一部分——存进 `ViewConfig` 就会随共享视图发给别人，而那是别人的习惯。工作台把它推给打开着的分析 runtime（`ViewRuntime.setAutoApply`，见 [runtime.md#改了就跑](runtime.md#改了就跑)），记录视图与仪表盘不读它。**偏好答复之前不推开**（`useViewList` 的 `preferences.status` 离开 `loading`）：视图按 id 打开不等偏好，缺省的开只代表「没说过」，不代表「还没读到」——否则一个关了它的读者在偏好到之前改的一下会自己跑掉；这期间改的，偏好答「开」时再跑，读失败按没说过算。**托盘开关的写失败由它的宿主结清**（#7919；工作台 `useAutoRun`、「新建分析」对话框，同经 `react/workbench/autoRun.ts` 的 `writeAutoRun`）：屏上没有地方给这一次写重试或放弃，所以放手它的结局（`settleFailedPreferenceWrite`），再读一遍偏好，开关显示存储里的值——结局未知而其实已写入的，开关就停在新值；再读也失败时才保持按下之前的值。开关下一行说明哪一种（`label.analysis.auto-run-unsaved` / `auto-run-unread`），经分析界面唯一的播报区在失败那一刻读一次（不是 alert：折叠托盘再打开会重画这一行，不能再读一遍），下一次按下或换了打开的视图时消失。一次按下在外（写入，失败时连同之后的重读）时开关只读、仍在 Tab 序里，不收第二次按下——否则第二次会被 `view.write.in-flight` 拒绝，或前一次迟到的答复盖过后一次。对话框换了数据之后才回来的结清不改开关：它读的是另一份数据的偏好。放手只对这种**只设一个值、不创建任何东西**的写入成立：发两次与发一次留下同样的存储；会创建东西的写入，未知结局由用户重试或放弃，不能悄悄放手。`WorkbenchController.setAutoRun` 照旧拒绝，但拒绝时已放手、已重读、已重新加载：它带的 handle 已不寻址任何写入，再试就是一次新的调用。这是下面「偏好冲突」一条在开关上的例外：开关没有地方要求再次确认，冲突由重读结清。（见 test/autoApply.test.ts「the auto-run preference」、test/autoRun.test.tsx「改了就跑: the tray’s switch」与 test/autoRunOutcome.test.tsx）
- **上次看的标签页（`lastTabs`）。** 仪表盘的读者切标签页时，工作台经 `ViewEngine.rememberTab(definitionId, instanceId, tabId)` 把它记在这一份偏好里（按仪表盘定义存、按实例 id 分），`open` 在宿主没指明标签页时读它、让板子直接从那一页开始跑（D22 E，用户「全按推荐」）。它是读者的而不是板子的：写进配置就会随共享板发给别人，也会让只切了标签页的板子变脏。它只是便利，所以**从不拒绝、从不留下结局**：一串快速切换只写最后一个（在途那一次落定后再写）；写失败就放手（`abandonWrite`），否则一个没结清的偏好写入会挡住管理器自己的排序与默认视图；读不到偏好时板子从第一页开。**不问许可**，理由与 `autoRun` 相同。（见 test/dashboardTabs.test.ts「where a board opens」）
- **删除与偏好。** 删除实例不写偏好。读取时忽略已不存在的 id；`reorder` 写的是列表里现有的顺序，已删的 id 自然离开 `order`。`lastTabs` 里的条目只在那个视图**本次会话里经本引擎确认删除**（`delete`）时剪掉，随下一次偏好写入（`reorder`、`setDefault`、`setAutoRun`、`rememberTab`）带走，不为它单独写一次；换了用户（`forgetCaller`）就忘掉这些删除。列表的回答从不抹掉 `lastTabs`：列表里没有不等于已删——共享与个人分两次查，视图可能在两次之间换了受众；快照可能落后或正在重建；列表可能被截断；`system:` 视图可能由另一个前端构建声明。别处删掉的视图，条目因此留着，读取时忽略。（`SummaryCache.gone`；见 test/preferencesPruning.test.ts、test/summaries.test.ts「the views it knows are gone」）
- **偏好冲突。** `setPreferences` 返回 `CONFLICT` 时重新加载偏好，保留用户本次意图并要求再次确认，不用最新 revision 静默重试。重载之后引擎已结清该冲突，原 handle 不再寻址任何写入，因此「再次确认」不是恢复动作而是一次**新写入**：`useViewManager().resubmit(key)` 只把用户那一半意图（`setDefault` 的默认值，或 `reorder` 的顺序）按刚读回的 revision 再提交一次，另一半留给对方刚写入的值；UI 在重载后把按钮换成 `label.manage.resubmit`。

## 冲突与未知结果

同一目标同一时刻最多一个在途写入。一次写入占的目标不止一个（`runtime/writeEffects.ts` 的 `writeKeys`）：它经过的 runtime，加上它写的东西——实例按 id，偏好按定义 id；不经 runtime 的创建还没有 id，按定义与标题。两次写入只要有一个目标相同就排在一起（`meet`），所以从列表改名、设受众或删除，与打开着的同一个视图的保存互相挡住，同一个视图开了两处也一样；目标全不相同的写入互不阻塞。（见 test/writeKeys.test.ts「what two writes contend for」）同一目标上存在未结清的 `unknown` 结局时，新的写入意图被 Engine 以 `view.write.unknown-pending` 拒绝，只有该结局自身的重试放行——否则一次未确认的首次保存再点一次就是两个实例；`rejected` 与 `conflict` 是明确答案，不阻塞新意图（冲突的选项里本就包括另存）。写入结果分四类：

| 结果                                              | runtime 状态                                         | UI 提供的选择                                                                                                                                                                                                                                                                                              |
| ------------------------------------------------- | ---------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 成功                                              | `markSaved(instance)`                                | 无                                                                                                                                                                                                                                                                                                         |
| `CONFLICT`                                        | `write = { kind: 'conflict', remote: ViewInstance }` | **重新加载**：保存冲突丢弃草稿（`saved = draft = remote`），改名、改受众与删除冲突只推进基线（`saved = remote`，`draft` 不变）；**覆盖**：以 `remote.revision` 重放原意图；**另存**（副本落地即 `abandonWrite` 结清原冲突写入——它就是这次冲突的出口，留着只会随 runtime 一起被释放，从此无人可重试或覆盖） |
| `FORBIDDEN` / `INVALID` / `NOT_FOUND`             | `write = { kind: 'rejected', issue }`                | 显示原因，草稿保留；可修改后作为新意图再保存（保存按钮因此不因 `rejected` 而禁用，只在 pending／草稿有 error／`unknown` 未结清／`conflict` 未作答时禁用）；**知道了**：`abandonWrite` 结清它，把那行拿掉——未打开实例的那一行同样有这个按钮，`rejected` 也可能仍持着 handle                                 |
| 超时、断线、`UNAVAILABLE`（请求已发出，结果未知） | `write = { kind: 'unknown', requestId, payload }`    | **重试**：同一 `requestId` 与正文再次提交，服务端去重后返回既有实例；**放弃**：清除写入状态，草稿保留                                                                                                                                                                                                      |

一次写入结清时的归属规则：

- 一次写入结清时只清空 runtime 上**属于它自己**的那个结局（按 `requestId` 比对）：冲突里另存出去的那份副本是一次独立写入，结清它背后的冲突不该把副本刚报出来的 unknown 从屏幕上抹掉。
- `WriteOutcome` 因此在打开另存对话框时记住原冲突的 `WriteState`，一旦 runtime 报的不再是它（副本落地、或副本自己拒绝／未知／冲突），就按 handle 把原冲突结清——从那一刻起界面上再没有别的地址能指到它；副本在发出前就被拒绝时 runtime 报的仍是原冲突，什么也不结清。
- 同理，未打开实例的一行新命令若要顶掉一个仍持着 handle 的 `rejected` 结局，先把那个 handle 结清再占位。
- 所有恢复按钮（重试、覆盖、重新加载、再次应用、知道了）在有写入在途时禁用——同一 handle 点两次，Engine 会以 `view.write.in-flight` 拒绝第二次，而那一行会把它报成用户这次点击的失败；队列里的恢复动作在队首还会再核对一次自己读到的 handle 是否仍是该 key 的结局，被前一条命令结清了就静默跳过并兑现 false。

结局的载体与恢复动作：

- 已打开视图的结局存放在 `ViewRuntimeState.write`；所有写入方法成功时兑现各自的结果，非成功时以 `ViewWriteError` 拒绝，其 `handle` 与 `state` 直接交给调用方，不必从 `pendingWrites()` 里猜测并发命令的归属。
- 未结清的结局同时登记在 `engine.pendingWrites()` 中，并可把 `handle` 传给同一组恢复动作，因此未打开实例的列表命令（`rename`、`delete`、偏好写入）同样可以重试、覆盖与放弃。
- 这四种结局的载体就是上述两处，对应的动作是 `engine.retryWrite`、`engine.abandonWrite` 与 `engine.resolveConflict`；三种结局都保留原 `requestId` 与原 `payload`（改名保留目标标题，保存保留提交的配置，创建保留 `intent` 以区分首次保存与另存，偏好保留完整的目标 `ViewPreferences`；偏好冲突的 `remote` 是最新偏好而不是实例），覆盖与重试重放的是原意图而不是当前草稿，创建意图的重试返回新实例供 UI 提供"打开"。
- `save` 等方法在非成功结局时先写入该状态再 reject，调用方据此展示选项。
- **落地的写入只推进它确实写在上面的基线**：打开着的同一实例只在基线是这次写入的起点（`payload.revision`）或已经是落地的那个修订时才跟着走（`follows`），否则留在原处。写入经过的那个 runtime 只多一种情形：基线还停在这次写入第一次发出时的地方（`DispatchOptions.ownerBaseline`）——「覆盖」从冲突带回的修订写起，视图却还在冲突之前的那个修订上。它此后若经别的冲突「重新加载」走开了，重试落地也不把它带回来，只清掉这次写入的结局。重试答回的可能是第一次尝试留下的旧修订，而那个视图此后已读到更新的；修订是不透明的，分不出谁新，跟着走就可能倒退。摘要缓存同一条规则：手里那份既不是起点也不是落地的，两份都不留，下一条按 id 的命令去问 store（`SummaryCache.note` 的 `from`）；这期间回来的列表照样列出这个视图，但不记住它的修订。已经存疑的，重试落地的保存、改名与设受众也不把答复记回去（`late`），第一次尝试的答复才算数。（见 test/writeKeys.test.ts「whether an open view follows a write that landed」「leaves the view a %s was sent through where a reload took it since」「remembers no older revision for a %s retried while what the view is now is in doubt」、test/summaries.test.ts「a write that lands on a view read since」）
- **晚到的答复不把视图带回旧修订**（`runtime/writeEffects.ts` 的 `heldNow`）：冲突带回的 `remote` 是撞上冲突那一刻的，读者可能过很久才处理；首次保存的重试答回的是创建时的那一份，其后可能已按 id 改过名。引擎在列表或打开着的视图里见过这个实例的别的修订时（既不是写入的起点，也不是答复说的那个），或见过它而此刻说不出是哪个修订时（经本引擎删除了，或一次落地让它存疑；`SummaryCache.knownRevision` 答 `null`，从没见过才是 `undefined`），「重新加载」与创建落地都向 store 再读一次，用读到的那份；「重新加载」读不到时冲突留着、什么都不动，读的期间又落地了一次写入的视图也留在原处。**重试**落地的创建总再读一次，不管列表列出过那个视图没有：答复是第一次尝试的结局，别的页签此后可能删掉了它，这里无从得知。创建落地（`createdNow`）读不到，或读到的配置已不是**提交的**那份，就按答复的修订绑定，下一次保存于是报冲突，而不是悄悄覆盖别人的配置；比的是提交的配置而不是答复里的，因为 store 读不回创建时那一版时，答的是现在的配置配上创建时的修订（`ViewWrites.landed`，#10689）。创建再读得到 `NOT_FOUND`，就是此后被删掉了：结清这次写入，草稿仍未保存，下一次保存重新创建；重试以空兑现，界面不说「已保存」，还没答复就被删的那次保存以 `view.write.not-found` 拒绝。放弃冲突只把手里那份从写入的起点换成 `remote`（`SummaryCache.note` 的 `late`）：是别的修订就两份都不留，手里没有就不记。（见 test/writeKeys.test.ts「an answer older than what was met since」）
- 未知结果不是失败也不是成功。重试成功即推进基线；放弃后草稿仍在，用户可再次保存，此时生成新的 `requestId`；放弃或重试之前，同一目标不接受新的写入。
- 删除遇到 `CONFLICT` 时刷新摘要后要求再次确认；手里的摘要若已是别的修订（删除在外时列表读到更新的），两份都不留，与落地同一条规则。

（见 test/engine.test.ts「ViewEngine write outcomes」与「ViewEngine write re-entrancy」）

`conflict`、`unknown`、`rejected` 这三条路径在 Storybook 里各有一条能上手操作的故事——已打开视图的 `WriteOutcome`、管理器行内的结局、删除冲突的二次确认，夹具存储 `stories/view-engine/outcomesStore.ts` 按需给下一次写入安排结局（冲突由一次抢先落库的真实写入制造，所以远端配置与 revision 都是真的）。

## 离开保护与导航

`dirty = draft 与 saved.config 不相等`。工作台在已打开的 runtime 之间切换不销毁 runtime，因此不提示。关闭一个 `dirty` 或存在 `unknown` 写入的 runtime 时要求确认；确认离开先结清当前 `WriteState`（`useLeaveGuard(state, { onLeave })`，工作台传 `commands.abandon`）再执行切换——runtime 随即被释放，而 Engine 会继续持有那个 handle，指着一个谁也够不到的 runtime。守卫在工作台里构造，位置在 `ViewSurface` 的 `MessagesProvider` 之外，所以工作台把自己的 `messages` 一并交给它（`useLeaveGuard(state, { messages })`），否则整页都被翻译了只有这个对话框还是英文。导航不取消在途写入：写入完成时 runtime 仍存在则更新它，已销毁则丢弃结果，服务端状态不受影响。不提供跨浏览器刷新的草稿恢复。

## 持久化端口与一致性

```ts
export interface ViewStore {
  // 一页一页地答：第一页不带游标，之后带上一页的 nextCursor，直到它为 null；顺序跨页不变。
  // engine.list 依次读到底、至多 RuntimeLimits.maxListedViews 个，包成 ViewListing { items, failed, cut? }
  list(definitionId: string, options?: ViewListOptions): Promise<ViewListPage>;
  get(id: string, options?: ReadOptions): Promise<ViewInstance>;
  create(
    input: Omit<ViewInstance, 'id' | 'revision'>,
    ctx: WriteOptions,
  ): Promise<ViewInstance>;
  save(
    id: string,
    config: ViewConfig,
    revision: string,
    ctx: WriteOptions,
  ): Promise<ViewInstance>;
  rename(
    id: string,
    title: string,
    revision: string,
    ctx: WriteOptions,
  ): Promise<ViewInstance>;
  delete(id: string, revision: string, ctx: WriteOptions): Promise<void>;
  changeAudience?( // 可选：设为共享／设为个人，id 不变
    id: string,
    audience: ViewAudience,
    revision: string,
    ctx: WriteOptions,
  ): Promise<ViewInstance>;
  getPreferences(
    definitionId: string,
    options?: ReadOptions,
  ): Promise<ViewPreferences>;
  setPreferences(
    definitionId: string,
    prefs: ViewPreferences,
    ctx: WriteOptions,
  ): Promise<ViewPreferences>;
  permissions?(definitionId: string): ViewPermissions; // 由应用预先取得，同步
}
export interface ReadOptions {
  readonly signal?: AbortSignal;
}
export interface ViewListOptions extends ReadOptions {
  readonly cursor?: string | null; // 上一页的 nextCursor；第一页不给
}
export interface ViewListPage {
  items: ViewInstanceSummary[];
  nextCursor: string | null; // 最后一页之后为 null
}
export interface WriteOptions extends ReadOptions {
  readonly requestId: string;
}
export class ViewStoreError extends Error {
  code:
    | 'CONFLICT'
    | 'NOT_FOUND'
    | 'FORBIDDEN'
    | 'UNAVAILABLE'
    | 'INVALID'
    | 'UNSUPPORTED'; // 后端根本没有视图存储（早于它发布的服务端）
  /** 实例写入冲突时服务端持有的那个实例。 */
  instance?: ViewInstance;
  /** 偏好写入冲突时服务端持有的那份偏好。 */
  preferences?: ViewPreferences;
  /** 改成个人被拒（`INVALID`）时，显示着它的共享仪表盘的标题，原样。 */
  boards?: readonly string[];
  /** `UNAVAILABLE` 时服务端答了话（5xx、它报的超时），不是网络不通。 */
  reachable?: true;
  /**
   * 对同一请求 id 的前一次尝试什么也没说：拒绝在后端查请求 id 之前就给出了
   * （网关、代理、门口或准入）；`UNAVAILABLE` 时是这一次什么都没有提交
   * （限流、节点忙或正在关闭、存储不可达）。`false`：写入已被最终拒绝，只是其后的
   * 读取失败或再次发出却什么都没有提交，没有哪一次还悬着。
   */
  undecided?: boolean;
  /** 后端自己的错误码（Wow 问题的 `code`），只供诊断。 */
  detail?: { code: string };
  // cause：适配器捕获的原始失败，即标准的 Error.cause
}
```

**「无法连接」只说给真连不上的。** `UNAVAILABLE` 而 `reachable` 时，Engine 的 Issue 是 `<命令>.unavailable.server`（「服务端暂时无法处理：{reason}」），写入的结局未知照旧、附 Issue `view.write.unavailable.server`；没有 `reachable` 才是「无法连接服务端」。某次尝试可能已经执行、结局未知的写入，重试遇到 `undecided` 的拒绝时仍是未知、仍用原来的请求 id；此前每次答复都说什么都没有提交的（限流、节点忙或正在关闭、存储不可达），拒绝就是拒绝。把未知的当成被拒绝，下一次保存就会换新的 id，已经落库的那次创建便成了两个视图（#10541、#10749，test/writeLedger.test.ts）。`UNSUPPORTED` 说「服务端未提供视图存储」，不说「这个视图已不存在」。（见 test/store.test.ts、test/engine.test.ts「says why the store refused a write」；`@ahoo-wang/wow-view-store` 的单元测试「a server with no view store」）

**列表顺序是端口的一部分**：系统视图、共享视图、个人视图，每种受众按创建先后。没有偏好时默认打开列表第一个，各 store 于是开同一个。**标题与配置大小的上限**也是：标题去空白后非空、至多 `MAX_VIEW_TITLE_LENGTH`（120），配置的 JSON 至多 `MAX_VIEW_CONFIG_BYTES`（240 KB，低于 WebFlux 默认缓冲的 256 KB 请求体，过大的配置于是遇到的是领域的拒绝而不是编解码器的 `IllegalState`）；服务端 `ViewConfigs` 是源头，`model/instance.ts` 照抄（test/storeLimits.test.ts 读 Kotlin 源码核对），Engine 发送前就拒绝（`view.title.too-long`、`view.config.too-large`），`MemoryViewStore` 与服务端一样拒为 `INVALID`，一致性套件两边都考。

**偏好的上限**同样如此，不合的写入拒为 `INVALID`：`order` 与 `lastTabs` 各至多 `MAX_PREFERENCE_ENTRIES`（6000，容得下宿主把 `maxListedViews` 调到 5000，再加上代码声明的视图）条；`definitionId`、`order` 与 `defaultInstanceId` 里的 id、`lastTabs` 的键与值都非空白、至多 `MAX_ID_LENGTH`（256）字，`order` 不重复；`definitionId` 另不含控制字符（`U+0000` 至 `U+001F`、`U+007F` 至 `U+009F`，原因见 [view-store-backend.md](view-store-backend.md) 10.6），视图自己的 `definitionId` 不受此限；整份偏好的 JSON 按 UTF-8 至多 `MAX_PREFERENCES_BYTES`（240 KB，五个成员都算上，没设的算作 `null`）。空白按 Kotlin 的 `isBlank` 判，不是 JS 的 `trim()`：`U+001F` 算，`U+FEFF` 不算。空的 `lastTabs` 等于没有：存为 `null`，读回来不带这个成员，两者互换不花 revision。一次写入带着整份偏好，所以只查它改动的成员：有这些上限之前存下的不合之处原样带回时不再查，不挡住别的成员的改动。`lastTabs` 只比存着的少几条（如剪掉已删的视图）、其余原样时也一样：剩下的旧条目不再查，也不为它量大小。`null` 例外：`order` 的元素或 `lastTabs` 的值是 `null` 时一律按空白拒绝，存着的也一样，因为契约里它们是字符串。服务端 `ViewPreferences` 是源头，`store/memoryViewRules.ts` 照抄；test/storeLimits.test.ts 读 Kotlin 源码核对数值，一致性套件的服务规则（test/conformance/viewStoreServiceRules.ts）两边都考。Tier 1 的 `importBundle` 导入旧的导出时，先去掉偏好里空白与重复的 id 再查，不因它们丢掉同一包里的视图（test/viewStoreTiers.test.ts）。

**冲突状态分两个成员，不是一个联合。** 一个 `remote?: ViewInstance | ViewPreferences` 编译得过，代价是每个用处都要 cast 一次：偏好冲突带回一个实例照样一路读作偏好。store 只填自己这次写的那一个；Engine 按 `payload.action` 读对应的那个成员，填错的那个读作没填，于是回落到自己回读一次（`store.getPreferences` 或 `store.get`），而不是被当真。构造函数第三个参数因此是 `{ instance }` 或 `{ preferences }`。（见 test/store.test.ts、test/writeLedger.test.ts「ignores a conflict state the write was not about」）

`ViewStoreError` 与其判定函数放在 `model/`：端口两侧都要说这门语言，运行时据此分类写入结局，却不能依赖任何 store 实现（[分层规则](README.md#分层与依赖规则)第 4 条要求 `runtime → store` 只取端口类型）。判定按结构而非 `instanceof`——`name` 为 `ViewStoreError` 且 `code` 是端口的码——因此第二份包副本或自行构造该形状的适配器同样被识别，而 HTTP 库里恰好带 `code: 'NOT_FOUND'` 的错误不会。引擎的其余错误（`ViewWriteError`、`ViewCommandError`、`ExportCancelledError`）的判定同一规则。

一致性策略两条：

1. **乐观版本。** 覆盖写携带期望 `revision`，不匹配抛 `CONFLICT`。Engine 把冲突暴露给 UI，用户选择"重新加载后覆盖"或"另存"。
2. **幂等 requestId。** 每个逻辑写入生成一次 requestId；超时或网络错误后的重试复用同一 requestId 与同一正文，服务端按 requestId 去重。Engine 在 UI 上把这种情况表述为"保存结果未知，可重试"，不把它当作确定失败，也不当作成功。

`ViewStore` 签发的实例 id 不得以 `system:` 开头，该前缀保留给代码声明的系统视图；Engine 合并列表时丢弃此类条目并报告 Issue，`MemoryViewStore` 在 `create` 时直接拒绝。

**一个 id 不给第二个视图。** 看板的面板与偏好有意留着被删视图的 id：面板据此说它的视图不在了，默认视图落回列表的第一个；下一个视图若拿到同一个 id，两处都会不声不响地换成它（#10465）。`MemoryViewStore` 没有快照时按序号签发（`orders-1`），被删视图的序号不再用；接了 `snapshot` 时，存下的视图活过这次页面加载，序号却从头数起，所以新视图的 id 由定义的 id 与这次 `create` 的 requestId 组成（`orders-<requestId>`）：引擎给的是 UUIDv7，不会重复，别的视图拿不到它，两个浏览器各自存的视图合并时也不相撞。宿主自己给的 requestId 若重复（每次页面加载从头数的计数器），视图照样存下，后面再加序号，跳过这个 store 见过的 id；在它没见过的页面里删掉的视图，id 仍可能再给出，所以 `newRequestId` 绝不能重复。同一次 `create` 经另一个 store 重发，会再建一个视图；引擎不会这样发，它的重试由写入账本经同一个 store 作答。已经存下的视图保留原来的 id。（见 test/deletedViewIds.test.ts）

本包只提供一个实现：`MemoryViewStore`。它是同步 Map 加自增 revision，服务测试、示例、Storybook 与"只查询不持久化"的场景；可选的 `snapshot: { load(); save(all); subscribe? }` 钩子把整份数据放进别处，不是第二个实现。Wow 后端的实现是另一个包 `@ahoo-wang/wow-view-store` 的 `WowViewStore`（[view-store-backend.md](view-store-backend.md)），Wow 宿主用它，不自己写；`examples/FetcherViewStore.ts` 只是给**不是 Wow** 的后端（带 `If-Match` revision 的 REST API）看的示例，下面说到它的两处都是这个意思。

**本地存储快照 `localStorageSnapshot(key)`**（2026-09-28 定）：开发与单用户宿主在没有后端时用它；补偿控制台在阶段 6 之前用过它，现在改用 `WowViewStore`（V3b）。它把整份状态作为一个 JSON 文档放进 `localStorage`，格式是 `{ instances, preferences }`，即 9.x 补偿控制台当时写在本地存储里的那份。两条规则：

1. **写不进去就是写失败。** `save` 把 `setItem` 抛出的（配额满、存储被禁）照样抛出；`MemoryViewStore` 撤回内存里这次改动，以 `ViewStoreError('UNAVAILABLE')` 拒绝，不记结局，所以同一 `requestId` 的重试会再写一次。选 `UNAVAILABLE` 而非 `INVALID`：负载没有错，写入确定没落地，恢复办法正是重试；运行时把它记为结局未知、给出重试，`reportingStore` 同时把它作为一次 `store` 失败交给 `onError`。端口不用改。错误带 `storage: true`（`ViewStoreError` 上可选的一项，只增不改），运行时据此给这条结局未知的写入附上 Issue `view.write.storage`，结局行的标题说「这个浏览器没能把这次修改存下来（存储已满或被禁用）。」而不是泛泛的「保存没有收到答复，可能已经成功」；重试与搁置照旧。（见 test/localStorageSnapshot.test.ts「is a failed save on screen and a store failure to onError」、test/saveActions.test.tsx「says a browser store that would not keep the write, and still offers the retry」）
2. **标签页之间先重读、再按 revision 比。** 版本戳就是状态里本来就有的 revision——每个实例一个，每个定义的偏好一个。每次写入前 `MemoryViewStore` 同步重读快照（`load` 保持同步），写入于是逐实例合并进另一个标签页存下的内容（新 id 也不会撞上），而基于已被越过的 revision 的写入照常是 `CONFLICT`，带着存着的那份，走已有的冲突流程；从不因为自己那份旧而覆盖。`storage` 事件（本 key 或 `clear()`）让 store 重载，不必等下一次写。读不懂的文档读作"没有"：构造时从空开始，写入前则保留内存里的那份，下一次写入替换它。

`localStorage` 没有跨标签页的原子读改写，重读与写在同一个同步任务里完成，窗口只剩浏览器自己的调度；对单用户足够，对多用户不够——多用户要服务端，Wow 上就是 `WowViewStore`。

不提供 IndexedDB 实现。Wow 业务应用总有后端，浏览器本地库不是保存视图的真实归宿；它需要事务内版本比较与浏览器测试矩阵，却没有一个消费者。

`getPreferences` 对**从未排序也从未设过默认**的定义答 `emptyPreferences()`（revision `'0'`）而不是抛错：这个 revision 就是第一次 `setPreferences` 的 `If-Match`，两个实现必须给同一个，否则同一份宿主代码对两个 store 发出的第一个请求就不一样。`MemoryViewStore` 一直如此，`examples/FetcherViewStore.ts` 把服务端的 404 映射成它。

`permissions` 是端口里唯一同步的方法——Engine 每次派发命令前都要问一次，问不起一个来回。HTTP 实现因此先取后答：示例 `examples/FetcherViewStore.ts` 用 `loadPermissions(definitionId)` 取一次并存下，`permissions()` 从存下的那份同步作答；**没取过的定义答"全部允许"**，与端口对"根本没实现 `permissions` 的 store"的缺省一致——服务端才是可信边界，这里只决定按钮亮不亮。服务端答复里没说到的那一项同样读作允许（沉默不是拒绝），只把它明确说到的那些收窄；答复没点名的实例（包括这次答复之后新建的）按 `instanceDefault` 算。

**改受众的端口规则**（`changeAudience`，全部由端口一致性测试守着）：与别的实例写入一样带期望 revision（过期是 `CONFLICT`，带 `instance`）、同一 `requestId` 的重放答第一次的结果、系统视图 `FORBIDDEN`、不存在 `NOT_FOUND`；另有两条自己的——**没变就是没写**：要求改成视图已有的受众时（先过 revision 检查）原样答回，revision 不动；**共享看板显示着的视图不改成个人**：`INVALID`，`boards` 是那几块看板的**标题**（原样，以键写的仍是键）——读者看到的句子由引擎说（`view.changeAudience.invalid.shared-boards`），`message` 只是 store 自己的话、供日志；服务端只给 id 的适配器要自己读出标题。`MemoryViewStore` 按存着的配置找「共享仪表盘或存储的系统仪表盘的面板里引用了它、且不是它自己的看板」，与服务一致（D486 ④）。

**端口一致性测试**（[view-store-backend.md](view-store-backend.md) 第 7、9 节）：`test/conformance/viewStoreConformance.ts` 的 `describeViewStoreConformance({ name, capabilities, connect })`，`connect()` 为每个用例给出一个后端，返回 `(ctx: { owner }) => ViewStore`——同一后端上两个 owner 是两个用户，同一 owner 开两次是两个客户端（两个标签页）；`capabilities` 声明 `owners`（多用户）、`personalViews`、`changeAudience`、`idempotentCreate`（`create` 经同一个 store 重试时是否答第一次的结果——Wow 服务端不去重，用户 2026-09-29 接受，**WowViewStore** 在同一个实例里先问重放路由，声明 `true`；其余写入的重放一律必考）与 `systemViews: { definitionId }`，不具备的能力对应的用例按名跳过。每个用例用新的定义 id，revision 只比变与不变（未写过的偏好是 `'0'` 除外）。本包在 `test/viewStoreConformance.test.ts` 上对 `MemoryViewStore` 与它的 `localStorage` 快照各跑一遍；`typescript/integration-test` 按工作区路径引入同一个文件去跑 **WowViewStore**（V3）；那边的 `tsconfig.test.json` 要把 `rootDir` 放宽到 `..`，否则 `tsc` 报 TS6059。它不进 `/testing`：那会把测试框架带进发布的入口。

不在本包内提供 HTTP 实现。`ViewStore` 只有八个方法（外加可选的 `changeAudience` 与 `permissions`），业务应用用自己的 fetcher 实现它约一百行，HTTP 状态码到 `ViewStoreError.code` 的映射在应用侧完成。官方后端若落地，其客户端随后端合同一起发布，而不是先在前端猜一份 REST 形状。服务端的授权、可见性过滤与 requestId 去重是可信边界，前端 `permissions` 只用于按钮可用性。
