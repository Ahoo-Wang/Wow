---
title: 文档治理
description: 让 Wow 文档保持权威、可发现、可复现，并且只有一个明确归属位置。
outline: deep
---

# 文档治理

Wow 按读者决定每类文档的位置，每类只放一处。本页给出原则、由原则得出的位置，以及每类文档的生命周期。

## 原则

1. **一份文档只有一类读者、一项职责。** 位置由读者决定：用户读文档站，模块维护者读模块旁边的文档，Agent 读 `AGENTS.md`。
2. **一个事实只有一个归属。** 每个当前事实只有一个权威页面；其他文档用一句话概括并链接过去。
3. **现状原地维护，历史交给 Git。** 直接更新归属页面，不新增带日期的后继文件。计划、评审记录和被取代的草稿不保留：issue、Pull Request 与 Git 历史就是归档。
4. **结论要有别人能重跑的证据。** 测量结果只有附带 commit、命令、环境与原始结果时才保留。
5. **生成的合同不是文档正文。** ABI 转储、API 报告、公开面清单和生成的客户端是受检查的产物，只能重新生成，不能手改。

## 规范目录

| 内容 | 读者 | 规范位置 |
| --- | --- | --- |
| 项目入口 | 评估者 | `README.md`、`README.zh-CN.md` |
| 仓库政策 | 贡献者 | `CONTRIBUTING.md`、`SECURITY.md`、`CODE_OF_CONDUCT.md` |
| 工作规则 | 贡献者与编码 Agent | 根目录 `AGENTS.md`（谁来定、构建与测试、先读哪一页），以及需要独立规则的子树中的 `AGENTS.md`（`.github/`、`typescript/` 与各 TypeScript 包）；`.github/RULES.md`（这些规则怎么改）；`CLAUDE.md` 只指向 `AGENTS.md` |
| 产品、架构、迁移、运维与参考文档 | 用户 | `documentation/docs/{en,zh}/`，唯一长期文档站；公开页面保持双语结构对称 |
| 文档静态资产 | 用户 | `documentation/docs/public/` |
| Mermaid 无法表达的图源 | 维护者 | `documentation/diagrams/`（随第一个文件创建） |
| 跨 JVM 模块或全仓的设计 | 维护者 | `documentation/designs/`；一页怎么写、一条决定怎么写，见其中的 `README.md` |
| 单个 TypeScript 包或应用的设计 | 该包的维护者 | `<package>/docs/design/` |
| 待办与评审发现 | 维护者 | GitHub 的 issue 与里程碑。`typescript/TODO.md`、`typescript/wow-view-engine/docs/design/todo.md` 与 `examples/eshop/DX-GAPS.md` 是旧清单，不再加新条目，条目都转成 issue 后删除 |
| 发布手册 | 发布维护者 | `RELEASING.md`（版本与发布）、`typescript/RELEASING.md`（npm）、`typescript/RELEASE_NOTES_TEMPLATE.md`；次版本的发布说明草稿放在 `typescript/release-notes/v<版本>.md`，发布后删除；`.github/release-notes/`，`package-deploy.yml` 填写的模板 |
| 可复现性能证据 | 维护者 | `test/benchmarks/results/` |
| Agent 能力 | 编码 Agent | `skills/`，给 Wow 的用户；`.agents/skills/`，给在本仓库干活的会话，第三方 Skill 的副本也在这里。每个 Skill 在 `.claude/skills/` 里有一个相对链接，各种 Agent 读的都是同一份 |
| 已发布模块用法 | 模块使用者 | `<module>/README.md` 与 `README.zh-CN.md` |
| Storybook 的场景目录 | Storybook 维护者 | `typescript/storybook/docs/scenarios.md` |
| 第三方声明 | 包的使用者 | `typescript/<package>/THIRD_PARTY_NOTICES.md` |
| Issue 与 Pull Request 模板 | 贡献者 | `.github/ISSUE_TEMPLATE/`、`.github/PULL_REQUEST_TEMPLATE` |
| 生成的合同 | 评审者 | `<module>/api/*.api`、`typescript/*/test/api/*.api.md`、`typescript/*/test/surface/*.txt` |

不要在 `document/` 或 `docs/superpowers/` 下跟踪文件。`docs/superpowers/` 继续作为 ignored 的本地 Agent 工作区，禁止 force-add 其中的 Spec、Plan、报告或 review package。

## 文档生命周期

### 长期文档

长期文档定义当前合同、架构边界、受支持迁移、运维过程或精确参考。在改变行为的同一个 Pull Request 中直接更新它的规范页面；修复改正因此变假的每一句，以及途中发现本来就错的句子。公开文档变更必须保持中英文结构和技术语义对齐。

任务指南与契约规范必须分层：**任务指南**（`guide/`、`typescript/`、`data/`、`operate/`）保持精炼、价值优先，聚焦上手与运维主路径；**详尽的编译器规则、Jackson 序列化、脱敏边界、兼容性与重试不变量**归位到 `reference/`，指南中用一句话概括并链接过去，避免每次缺陷修复把教程重新堆砌成规范长文。

### 就近文档

模块 README、包内设计文档与 Skill 指令不是第二套文档站。它们只解释本地制品或可执行 Agent 能力，更广泛的概念应链接 VitePress。不要在这些文件中复制完整架构、迁移或配置指南。

### 设计记录

`documentation/designs/` 的一页怎么写、一条决定怎么写，只写在它的 [README](https://github.com/Ahoo-Wang/Wow/blob/main/documentation/designs/README.md) 里。单个 TypeScript 包或应用的设计留在它自己的 `docs/design/`。每个用户可见的合同都在对应的文档站页面上：文档站可以链接设计页说明缘由，但合同本身不依赖设计页。

### 待办

已决定但未完成的事项与尚未处理的评审发现都是 GitHub 的 issue，一事一条，做完即关闭。不要提交记录进度、路线图或评审发现的页面。issue 怎么写见 [CONTRIBUTING.md](https://github.com/Ahoo-Wang/Wow/blob/main/CONTRIBUTING.md)。

### 可复现实验证据

实验材料只有同时记录以下信息才保留：

1. 被测 commit 或不可变源码版本；
2. 精确命令与参数；
3. 相关运行时、依赖和环境事实；
4. 足以校验结论的原始或派生结果；
5. 打包资产的校验和或其他完整性机制。

保留的性能证据放在 `test/benchmarks/results/`，与能重跑它的基准放在一起。重复资产、不可验证实验，以及当前文档或 Benchmark 报告已不再使用的证据直接删除。

### 临时工作材料

实施计划、评审记录、临时 QA 对比和已完成的 rewrite plan 都是工作材料。工作期间放在 ignored 的本地工作区或 Pull Request 中。还没有代码的设计写在它的 issue 里，细节随第一个用到它的代码写进设计页。长期结论合并进它的页面后，删除这些材料。

## 何时判定为过期

满足任一条件即可判定文档过期：

- 规范页面已经拥有相同结论；
- 文档描述的 API、版本、类型、路由、配置或架构已经删除；
- 文档只描述一个已完成变更的实施过程，不再定义当前合同或缘由；
- 实验证据无法复现或校验；
- 新事实来源已经拥有同一主题，旧文件没有额外的受支持差异。

不要仅按日期删除。删除前必须检查入站链接，并与当前源码、测试和规范文档比较。若文件仍包含唯一且有效的知识，先迁移知识，再在同一 Pull Request 删除旧文件。

## 早期版本

文档站只记录当前主版本。上一个主版本的页面留在它的维护分支上（Wow 9.x 是 `v9`），由文档站构建后发布在 `/9.x/` 下，不复制进当前的目录。

有直接后继页的旧 URL 由跳转表 `documentation/docs/.vitepress/redirects.mjs` 维持：构建时为每一条写一个静态页面，把读者送到后继页。跳转表有上限，也会到期：它写明自己在哪个版本删除，项目到达那个版本后 `documentation/test/redirects.test.mjs` 就会失败；某条的来源重新成为页面、或目标不是页面时，同样失败。其他旧 URL 落到 404 页，那里指向 `/9.x/`。

## 图表与资产

- Mermaid 支持的图全部使用 fenced Mermaid。
- 不在 Mermaid 源旁提交生成 SVG。
- PlantUML 只保留 Mermaid 不支持的用例图等类型，并集中到 `documentation/diagrams/`。
- 只有文档运行时无法渲染规范图源时才保留渲染资产。
- 删除无引用截图与重复资产；logo、徽章和当前产品截图放在 `documentation/docs/public/`。

## 清理

清理按同样的步骤进行，每批一个可审阅的 Pull Request：

1. 盘点受跟踪文档、资产、链接和归属；
2. 把每项标记为保留、迁移、归位或删除；
3. 删除旧来源前先迁移唯一且有效的知识；
4. 把可复现实验证据归位到所属模块；
5. 删除过期链接、导航条目、重复资产和过期页面；
6. 在 Pull Request 正文列出迁移与删除路径，不再提交另一份清理报告；
7. 每批完成构建和 review 后再开始下一批。

## 自动检查

`.github/scripts/docs-layout.mjs`（`pnpm check:docs-layout`）作为 `ci.yml` 的 `docs-layout` 作业在每个 Pull Request 上运行，计入 `ci-gate`。它只读取受跟踪的文件，遇到以下情况失败：

- `document/` 或 `docs/superpowers/` 下有受跟踪的文件；
- Markdown 出现在[规范目录](#规范目录)之外；
- PlantUML 出现在 `documentation/diagrams/` 之外；
- SVG 与同名的 `.mmd` 或 PlantUML 图源放在一起；
- 规则文件（`AGENTS.md`、`CONTRIBUTING.md`、`RELEASING.md`、`RULES.md`）或设计页里的相对链接或锚点指不到地方；
- 它们在反引号里点名的测试、脚本或工作流已经不在，或源码点名的设计页已经不在；设计页里写“没取”的那一行除外；
- 根 `AGENTS.md` 的“Read this first”写了不存在的目录或页；
- 规则文件或设计页超过其字节上限；
- 设计页里的一条决定超过 1,000 字节。

同一个作业还运行 `.github/scripts/docs-samples.mjs`（`pnpm check:docs-samples`）。`<!-- sample: <路径>[#<区域>] -->` 之后的代码块必须与仓库里的那个文件（去掉许可证头）或其中那个 `// region`、SQL `-- == <分节> ==` 或 JSON 点路径成员逐字相同；后端冻结示例与协议示例可将代码块留空，由 VitePress 在构建 HTML 与生成 Markdown/LLMs 产物时直接从源文件展开，无需在 Markdown 中保留第二份副本；文件由所属模块编译与测试。它同时校验中英文 `reference/protocols.md` 均包含所有消息信封与日志存储示例。带 `package` 或 `import` 行的 Kotlin 或 Java 代码块必须是这样的样例，或者标明 `<!-- sample: fragment -->`。展示 9.x 代码的块（迁移时会用到）改为标明 `<!-- sample: 9.x -->`。不是样例的 Kotlin 或 Java 代码块里，每个 `import me.ahoo.wow.…` 都必须是某个已发布模块 ABI 转储（`<模块>/api/*.api`）里的声明。它读取文档站的页面、根目录的 README 与 Skills。

`.github/scripts/docs-consistency.mjs`（`pnpm check:docs-consistency`）也在这个作业里运行。每个英文页面都有对应的中文页面，反之亦然；生成的页面可以只有英文。两者的标题层级序列与代码块的语言序列必须一致。YAML 或 properties 代码块里设置的每个 `wow.*` 键，都必须是 Spring Boot 配置元数据里的键，按 Spring 的宽松绑定规则比较。页面和代码打印的消息都不给出往 Wow 的表或集合里写数据、或从中删数据的语句：没有人绕过 Wow 改它的数据。`docs-hand-writes.mjs` 查出这类语句的常见写法，允许保留的少数几条连同理由列在它的 `ALLOWED` 里；页面只用文字说的，由审核来读。

配置项、平台模块的配置项、错误码、注解、Manifest 格式、已发布模块与 API 级别的参考页（`reference/{configuration,module-configuration,error-codes,annotations,manifest,modules,api-levels}.md`）由 `.github/scripts/docs-reference.mjs`（`pnpm check:docs-reference`）从源码生成，`operate/{performance,postgresql}.md` 中的基准数据块与行内数字以及 `typescript/compatibility.md` 里 TypeScript 各包的 `@experimental` 声明列表也是（与查询 API 中某个 `@ExperimentalWowApi` 声明同名的 TypeScript 声明没有标 `@experimental` 时同样失败）；提交的页面与源码给出的不一致时，同一个作业失败。改动源码时，在同一个改动里用 `pnpm docs:reference` 重新生成。

同一工作流的 Documentation 作业在文档站或其示例变化时，用锁定的依赖构建 VitePress 站点。该检查只看结构：文档是否仍然有效、是否只有一个归属、是否是改头换面的工作材料，仍由 review 判断。

`scripts/pre-push.sh` 在推送前跑 `docs-layout` 作业的检查与格式检查，只要几秒。安装命令写在它的开头；`git push --no-verify` 可以跳过。

## Review 清单

- 当前主题是否只有一个权威页面，并且与行为变更在同一个 Pull Request 中更新？
- 任务指南是否保持精炼、聚焦主路径，而详尽的编译器、序列化、脱敏、兼容性与重试不变量已归位到 `reference/`？
- 中英文公开页面是否结构对齐？
- 模块 README、包内设计与 Skill 是否通过链接复用，而不是复制广泛指南？
- 设计变了的，是否在同一个 Pull Request 里改了它的页面，用户可见的合同是否都已进入文档站？
- 每个保留实验是否可复现并归属 `test/benchmarks`？
- 被删除路径是否已无入站链接？
- Pull Request 是否避免提交 Plan、评审记录、生成构建输出和本地 Agent 状态？
- 文档布局检查、VitePress 构建和 `git diff --check` 是否通过？
