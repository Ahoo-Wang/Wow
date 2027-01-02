---
title: Documentation Governance
description: Keep Wow documentation authoritative, discoverable, reproducible, and owned by one canonical location.
outline: deep
---

# Documentation Governance

Wow keeps each kind of documentation in one place, chosen by who reads it. This page states the principles, the resulting locations, and the lifecycle each kind of document follows.

## Principles

1. **A document has one reader and one job.** Its location follows from the reader: users read the site, maintainers of a module read beside the module, agents read `AGENTS.md`.
2. **One fact, one owner.** Every current fact has exactly one authoritative page. Other documents summarize it in a sentence and link to it.
3. **The present lives in place; the past lives in Git.** Update the owning page instead of adding a dated successor. Plans, reviews and superseded drafts are not kept: the issue, the pull request and Git history are the archive.
4. **A claim needs evidence someone else can rerun.** Keep measurements only with the commit, command, environment and raw results that reproduce them.
5. **Generated contracts are not prose.** ABI dumps, API reports, surface lists and generated clients are checked artifacts; they are regenerated, never edited by hand.

## Canonical Locations

| Content | Reader | Canonical location |
| --- | --- | --- |
| Project introduction | Evaluators | `README.md`, `README.zh-CN.md` |
| Repository policy | Contributors | `CONTRIBUTING.md`, `SECURITY.md`, `CODE_OF_CONDUCT.md` |
| Working rules | Contributors and coding agents | Root `AGENTS.md` (who decides what, build and test, which page to read first) and a scoped `AGENTS.md` in a subtree that needs its own rules (`.github/`, `typescript/`, each TypeScript package); `.github/RULES.md` (how these rules are changed); `CLAUDE.md` only points to `AGENTS.md` |
| Product, architecture, migration, operations and reference documentation | Users | `documentation/docs/{en,zh}/`, the only long-term documentation site; public pages stay structurally bilingual |
| Static documentation assets | Users | `documentation/docs/public/` |
| Diagram sources Mermaid cannot express | Maintainers | `documentation/diagrams/` (created with its first file) |
| Design spanning JVM modules or the repository | Maintainers | `documentation/designs/`; its `README.md` says how a page and a decision are written |
| Design of one TypeScript package or application | Maintainers of that package | `<package>/docs/design/` |
| Open work and review findings | Maintainers | GitHub issues and milestones. `typescript/TODO.md`, `typescript/wow-view-engine/docs/design/todo.md` and `examples/eshop/DX-GAPS.md` are older lists that take no new entry and go once their entries are issues |
| Release runbooks | Release maintainers | `RELEASING.md` (versions and publishing), `typescript/RELEASING.md` (npm), `typescript/RELEASE_NOTES_TEMPLATE.md`; a minor release's notes draft in `typescript/release-notes/v<version>.md`, deleted once the release is published; `.github/release-notes/`, the templates `package-deploy.yml` fills |
| Reproducible performance evidence | Maintainers | `test/benchmarks/results/` |
| Agent capabilities | Coding agents | `skills/`, for users of Wow; `.agents/skills/`, for work in this repository, vendored third-party ones included. Each has a relative link in `.claude/skills/`, so that every agent reads the one copy |
| Published module usage | Module users | `<module>/README.md` and `README.zh-CN.md` |
| Storybook's scenario catalog | Storybook maintainers | `typescript/storybook/docs/scenarios.md` |
| Third-party notices | Package users | `typescript/<package>/THIRD_PARTY_NOTICES.md` |
| Issue and pull request templates | Contributors | `.github/ISSUE_TEMPLATE/`, `.github/PULL_REQUEST_TEMPLATE` |
| Generated contracts | Reviewers | `<module>/api/*.api`, `typescript/*/test/api/*.api.md`, `typescript/*/test/surface/*.txt` |

Do not track files under `document/` or `docs/superpowers/`. `docs/superpowers/` remains an ignored local agent workspace; do not force-add its specs, plans, reports or review packages.

## Lifecycle

### Durable documentation

Durable documentation defines a current contract, architecture boundary, supported migration, operational procedure, or exact reference. Update its canonical page in place in the same pull request that changes the behavior; a fix corrects each sentence it makes false, and each it finds false on the way. Public documentation changes keep the English and Chinese structure and technical meaning aligned.

Keep task guides and contract specifications separate: **task guides** (`guide/`, `typescript/`, `data/`, `operate/`) stay concise, value-first, and focused on the Day-1/Day-2 golden path, while **exhaustive compiler, Jackson, masking, compatibility, and retry contract invariants** live in `reference/` (linked from the guides in one sentence) so bug-fix PRs do not re-bloat tutorials into specification walls.

### Co-located documentation

Module READMEs, package design documents and Skill instructions are not competing documentation sites. They explain a local artifact or an executable agent capability and link to VitePress for broader concepts. Do not copy complete architecture, migration, or configuration guidance into them.

### Design records

How a page of `documentation/designs/` and a decision in it are written is said in one place, its [README](https://github.com/Ahoo-Wang/Wow/blob/main/documentation/designs/README.md). The design of a single TypeScript package or application stays in its `docs/design/`. Every user-visible contract is on its site page: the site may link a design page for the reason, and never depends on one for the contract itself.

### Open work

Decided but unfinished work and open review findings are GitHub issues, one item each, closed when the work is done. Do not commit a page that keeps progress, a roadmap or a list of findings. [CONTRIBUTING.md](https://github.com/Ahoo-Wang/Wow/blob/main/CONTRIBUTING.md) says how an issue is written.

### Reproducible evidence

Keep experimental evidence only when it records all of the following:

1. the tested commit or immutable source revision;
2. the exact command and parameters;
3. the relevant runtime, dependency, and environment facts;
4. raw or derived results sufficient to verify the stated conclusion;
5. checksums or another integrity mechanism when artifacts are bundled.

Retained performance evidence lives in `test/benchmarks/results/`, next to the benchmarks that can rerun it. Remove duplicated artifacts, unverifiable experiments, and evidence for conclusions no current document or benchmark report uses.

### Ephemeral work

Implementation plans, review notes, temporary QA comparisons, and completed rewrite plans are working material. Keep them in ignored local workspaces or in the pull request while the work is active. A design that has no code yet goes into its issue, and its detail into the design page with the first code that uses it. Once the durable conclusion is merged into its page, delete the working material.

## When Documentation Is Expired

A document is expired when any of these conditions apply:

- a canonical page already owns the same conclusion;
- its API, version, type name, route, configuration, or architecture has been removed;
- it describes how a completed change was implemented but defines no current contract or rationale;
- its evidence cannot be reproduced or verified;
- a newer source owns the same topic and the older source adds no supported distinction.

Do not delete by date alone. Before deletion, search inbound links and compare the content with current source, tests, and canonical documentation. If the file contains unique current knowledge, migrate that knowledge first and delete the old file in the same pull request.

## Earlier Versions

The site documents the current major version only. The pages of an earlier major stay on its maintenance branch (`v9` for Wow 9.x), which the site builds and serves under `/9.x/`; they are not copied into the current tree.

An old URL that has a direct successor on the site keeps working through the redirect table, `documentation/docs/.vitepress/redirects.mjs`: the build writes a static page for each entry that sends the reader to its successor. The table is bounded and expires: it names the version it is deleted in, and `documentation/test/redirects.test.mjs` fails once the project reaches that version, as it does when an entry's source is a page again or its target is not one. Any other old URL reaches the 404 page, which points to `/9.x/`.

## Diagrams and Assets

- Use fenced Mermaid for every diagram Mermaid supports.
- Do not commit a generated SVG beside Mermaid source.
- Keep PlantUML only for unsupported kinds such as use-case diagrams, under `documentation/diagrams/`.
- Keep a rendered asset only when the documentation runtime cannot render its canonical source.
- Remove unreferenced screenshots and duplicate assets; keep logos, badges, and current product screenshots in `documentation/docs/public/`.

## Cleanup

A cleanup follows the same procedure, one reviewable pull request per batch:

1. inventory tracked documentation, assets, links, and owners;
2. classify each item as keep, migrate, relocate, or delete;
3. migrate unique current knowledge before deleting its source;
4. relocate reproducible evidence to its owning module;
5. remove stale links, navigation entries, duplicate assets, and expired pages;
6. list migrated and deleted paths in the pull request body instead of committing another cleanup report;
7. build and review each batch before starting the next.

## Enforcement

`.github/scripts/docs-layout.mjs` (`pnpm check:docs-layout`) runs on every pull request as the `docs-layout` job of `ci.yml`, part of `ci-gate`. It reads only the tracked files and fails when:

- a file is tracked under `document/` or `docs/superpowers/`;
- Markdown is added outside the locations in [Canonical Locations](#canonical-locations);
- PlantUML is added outside `documentation/diagrams/`;
- an SVG sits beside a `.mmd` or PlantUML source of the same name;
- a relative link or an anchor of a rule file (`AGENTS.md`, `CONTRIBUTING.md`, `RELEASING.md`, `RULES.md`) or a design page leads nowhere;
- one of them names in backticks a test, a script or a workflow that is gone, or a source names a design page that is; a line of a design page that says what was not taken may;
- "Read this first" in the root `AGENTS.md` names a directory or a page that does not exist;
- a rule file or a design page exceeds its byte limit;
- a decision in a design page has more than 1,000 bytes.

`.github/scripts/docs-samples.mjs` (`pnpm check:docs-samples`) runs in the same job. A fenced block after `<!-- sample: <path>[#<region>] -->` must equal that file of the repository, without its license header, or that `// region`, SQL `-- == <section> ==`, or JSON dot-path member of it; frozen backend and protocol samples may leave the fenced block empty so VitePress expands the live file directly into both rendered HTML and generated Markdown/LLMs output without keeping a second copy in Markdown; the module that owns the file compiles and tests it. It also checks that both `reference/protocols.md` pages include every message-envelope and stored-log sample. A Kotlin or Java block with a `package` or `import` line must be such a sample, or say `<!-- sample: fragment -->`. A block that shows 9.x code, as a migration does, says `<!-- sample: 9.x -->` instead. In a Kotlin or Java block that is no sample, each `import me.ahoo.wow.…` must name a declaration of a published module's ABI dump (`<module>/api/*.api`). It reads the site's pages, the root READMEs and the Skills.

`.github/scripts/docs-consistency.mjs` (`pnpm check:docs-consistency`) runs there too. Every English page has a Chinese page and the other way round, except a generated page, which may be English only; the two share their headings by level and their code blocks by language. Every `wow.*` key that a YAML or properties block sets is a key of the Spring Boot configuration metadata, compared as Spring binds it. No page, and no message the code prints, gives a statement that writes rows to a table or a collection of Wow's, or takes them away: nobody changes Wow's data around Wow. `docs-hand-writes.mjs` finds the usual forms of such statements, and its `ALLOWED` lists the few that may stand, each with its reason; what a page says in words alone is for its review.

The reference pages of the configuration keys, the platform modules' configuration keys, the error codes, the annotations, the Manifest format, the published modules and the API levels (`reference/{configuration,module-configuration,error-codes,annotations,manifest,modules,api-levels}.md`) are generated from their sources by `.github/scripts/docs-reference.mjs` (`pnpm check:docs-reference`), and so are the benchmark blocks and inline figures in `operate/{performance,postgresql}.md` and the list of the TypeScript packages' `@experimental` declarations in `typescript/compatibility.md` (which also fails when a TypeScript declaration named as an `@ExperimentalWowApi` one of the query API is not `@experimental`); the same job fails when a committed page is not what the sources give. Regenerate them with `pnpm docs:reference` in the change that changes a source.

The Documentation job of the same workflow builds the VitePress site with the locked dependency graph whenever the site or its samples change. The check is structural: whether a document is current, has one owner, or is working material in disguise remains a review question.

`scripts/pre-push.sh` runs the checks of the `docs-layout` job and the formatting check before a push, in a few seconds. The command at its head installs it; `git push --no-verify` skips it.

## Review Checklist

- Is there exactly one authoritative current page for the topic, updated in the same pull request as the behavior?
- Do task guides stay concise and value/task-first, with exhaustive compiler, Jackson, masking, compatibility, and retry invariants placed in `reference/`?
- Are English and Chinese public pages structurally aligned?
- Do local READMEs, package designs and Skills link instead of copying broad guidance?
- Did a changed design change its page in the same pull request, and has every user-visible contract reached the site?
- Is every retained experiment reproducible and owned by `test/benchmarks`?
- Are deleted paths free of inbound links?
- Does the pull request avoid tracked plans, review notes, generated build output, and local agent state?
- Do the documentation layout check, the VitePress build and `git diff --check` pass?
