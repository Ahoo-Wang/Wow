# TypeScript Packages - Agent Instructions

These rules apply under `typescript/` and to the pnpm workspace files at the repository root. The root `AGENTS.md` still governs Kotlin, Gradle and everything else.

## Migration In Progress

The packages here (`wow-client`, `wow-react`, `wow-view-engine`, `wow-generator`, `storybook`, `integration-test`) moved from [fetcher](https://github.com/Ahoo-Wang/fetcher) for Wow 9.2; the move is complete, and its record is in git history. How an application moves from the 9.x packages to V10 is the documentation's `migrate/http-and-clients` page.

## Packages

| Directory           | Package                                              | Published       | Moved from fetcher                                                                      |
| ------------------- | ---------------------------------------------------- | --------------- | --------------------------------------------------------------------------------------- |
| `wow-client/`       | `@ahoo-wang/wow-client`                              | yes             | `@ahoo-wang/fetcher-wow`                                                                |
| `wow-react/`        | `@ahoo-wang/wow-react`                               | yes             | Wow hooks of `@ahoo-wang/fetcher-react`                                                 |
| `wow-generator/`    | `@ahoo-wang/wow-generator` (CLI `wow-generator`)     | yes             | fetcher's generator                                                                     |
| `wow-view-engine/`  | `@ahoo-wang/wow-view-engine`                         | yes, from 9.2.0 | `@ahoo-wang/fetcher-view-engine`                                                        |
| `wow-view-store/`   | `@ahoo-wang/wow-view-store`                          | yes, from 9.2.0 | — (new: the view engine's `ViewStore` on the `view-store/` server)                      |
| `wow-ai-tools/`     | `@ahoo-wang/wow-ai-tools`                            | yes, from 10.0  | — (extracted from `wow-client/tools` and `wow-view-engine/{tools,tool-registry}`, D644) |
| `storybook/`        | `wow-storybook`                                      | never           | fetcher's `.storybook` and the view-engine, shared and Wow query stories                |
| `integration-test/` | `wow-integration-test` (the V10 view store contract) | never           | wow cases of fetcher's `integration-test`                                               |

Each package keeps its own `AGENTS.md` with package-specific rules. Generated code imports `@ahoo-wang/wow-client`.

## Workspace

The pnpm workspace root is the repository root:

| File                                                 | Role                                                                               |
| ---------------------------------------------------- | ---------------------------------------------------------------------------------- |
| `package.json`                                       | Private root; scripts and shared dev tooling only                                  |
| `pnpm-workspace.yaml`                                | Members (`typescript/*`, the V10 apps, `documentation`) and the dependency catalog |
| `pnpm-lock.yaml`                                     | The only JavaScript lockfile in the repository                                     |
| `tsconfig.base.json`                                 | Compiler options that package `tsconfig.json` files extend                         |
| `eslint.config.js`, `.prettierrc`, `.prettierignore` | Lint and format rules for this toolchain                                           |

```bash
pnpm install
pnpm build:typescript     # Build the packages; they import each other through dist
pnpm lint                 # Root scripts, then ESLint inside each typescript/* package
pnpm typecheck            # tsc --noEmit in every typescript/* package, integration-test with its tests (build first)
pnpm test                 # Unit tests of every package except integration-test (build first)
pnpm test:ci-scripts      # node --test for .github/scripts
pnpm --filter <package>... build
pnpm --filter <package> exec vitest run --maxWorkers=3 <file>
```

- Add external dependencies to the `catalog` in `pnpm-workspace.yaml` and reference them with `catalog:`. Reference workspace packages with `workspace:`.
- Never add another lockfile, a nested `pnpm-workspace.yaml`, or `shamefully-hoist`. A package that needs a dependency declares it.
- Prettier covers only the paths `.prettierignore` re-includes. The V10 apps and the documentation site keep their own styles.

## Dependency Direction

- Dependencies point one way: Wow → fetcher. Every `@ahoo-wang/fetcher*` package comes from npm through the catalog and is a peer dependency of the publishable packages. Nothing in fetcher may depend on `@ahoo-wang/wow-*`.
- Workspace packages depend on each other through peer dependencies with `workspace:~`, which becomes `~x.y.z` on publish.

## Versions And Releases

- The single version source is `version` in the root `gradle.properties`. Maven and npm release together under the same tag.
- From 10.0.0 on, a declaration that is not marked `@experimental` breaks only in the next major; a marked one may break in an `x.Y.0`, never in a patch. Mark every break with `!` in the conventional commit. Release admission (`.github/scripts/release-admission.mjs`) enforces this.
- `pnpm set-version <version>` rewrites `gradle.properties` and every workspace `package.json`; `pnpm check:versions` (run by `quality`) fails when they disagree.
- V10 keeps no compatibility code (decision D1): no `@deprecated` alias kept for old callers and no `// compat(...)` marker; `ArchitectureRules` in `:architecture` checks the Kotlin sources for both.
- A new public package must be added to `PUBLISHED` or `HELD_BACK` in `.github/scripts/publish-npm.mjs`. All six public packages are `PUBLISHED`, five of them from 9.2.0 and `wow-ai-tools` from 10.0; every list of "the published packages" (package check, rollback, audit, Trusted Publisher) is that one.
- A pull request that breaks a published package's surface, or REST, configuration, storage or wire behaviour, says so: a `!` title, or the PR template's **Breaking** box, which labels it `breaking-change`, plus a `## Breaking` section. A `## Behaviour changes` section is for what is visible but not breaking and adds no label. Release admission reads the title and the label: it keeps the change out of a patch release and requires the x.Y.0 release notes to name it.
- A peer is only a package the built code loads or the published declarations reference. A package used only for types that the build erases (wow-generator's `@ahoo-wang/fetcher-openapi`) is a devDependency, and a package declares no peer it never imports just because a package it uses needs it (wow-react does not declare wow-client's `@ahoo-wang/fetcher-eventstream`). The one exception is wow-generator's `@ahoo-wang/wow-client`: its built code loads none, yet the peer, optional, holds the generated code's wow-client to the generator's minor when installed (compatibility page), and an OpenAPI-only user need not install it.
- TypeScript 6 is the minimum, and CI tests 6.0 through the latest 7.x: `package-check.mjs` compiles the consumers of the packed packages under both (`TYPESCRIPT_VERSIONS`). No package declares a `typescript` peer; the range lives in the docs (compatibility page, READMEs).
- Public packages declare `engines.node` equal to the root's (`>=22.12.0`) and take every external peer range from the named catalog `catalog:peers`, never the default catalog: peer ranges are a published contract that Renovate only widens. Raise a lower bound by hand, and only in an `x.Y.0` release.
- `node .github/scripts/package-check.mjs` (the `package` job; the release's `npm-pack` with `--only static` and `npm-check` with `--only consumer`) checks the packed tarballs: publint, types under node16, nodenext and bundler resolution, and a fresh npm project that imports, requires and runs them. Run it after `pnpm build:typescript` when you change a `package.json`, an entry point or the build. With `--registry` it runs the same consumer checks on the versions npm serves; the release workflow's `npm-smoke` job runs it after `npm-deploy`.
- Releasing, including the first npm release and rolling a broken release back, follows [RELEASING.md](RELEASING.md). Release notes follow [RELEASE_NOTES_TEMPLATE.md](RELEASE_NOTES_TEMPLATE.md).

### Size ceilings

Size is not a target; function and experience come first. The ceilings only catch an accidental blow-up, such as a dependency bundled by mistake or a chunk that stopped being lazy. Each package's `scripts/verify-package.mjs`, which its `build` runs in CI and in the release's `npm-pack`, weighs its entries through `.github/scripts/size-budget.mjs`. An entry's weight is the entry module plus every module of the package it imports statically, gzipped at level 9. External packages are not counted, and a dynamic `import()` is weighed on its own. Each weight is held under a ceiling in the package's `scripts/size-budget.json`: `wow-client`'s root and `/dsl`; `wow-react`'s root; `wow-view-store`'s root; and `wow-view-engine`'s `.`, `./react`, `./ui`, `./testing`, `./react-router`, the lazily loaded chart chunk, `styles.css` and `themes.css`. A ceiling is set about 15–20% above what it measured. A failure names the entry, the measured size and the ceiling. If the growth is intended, raise the ceiling in the same pull request, again to about 15–20% above the new size, update its `reason`, and say so in the pull request.

## Code

- Strict TypeScript, ES modules, type-only imports (`consistent-type-imports`), and the Apache 2.0 header used across the repository.
- Before touching shadcn/Base UI components, load the repository skill `.claude/skills/shadcn`. Prefer existing shadcn and Base UI components and tokens over hand-written ones.
- Do not duplicate authoritative server `:query` validation rules in TypeScript clients: keep client preflight limited to JSON container shapes, safety caps, and confidential/masked/non-comparable field blocking, and rely on authoritative server RFC 9457 `ProblemDetails.violations` for semantic query, aggregation, and descriptor validation and recovery hints.
- Enforce sensitive/withheld field policies once at the canonical projection boundary (`O(1)` boundary, e.g. `projectForAssistant`) rather than scattering ad hoc redaction patches across `N` downstream tools.

## Flaky Tests

A test that fails and then passes at the same commit is a defect, in the test or in the product. [#3339](https://github.com/Ahoo-Wang/Wow/pull/3339) is the worked example.

- **No retries.** Do not add `retry` to Vitest or the Storybook runner, and do not raise a timeout to make a failure go away. A re-run in CI is for confirming a flake, not for merging past one.
- **Fix the root cause**, then say in the pull request what the cause was (a race in the product, or a test waiting on the wrong signal) and what evidence showed it.
- **Or quarantine it**, when the fix cannot land right away: skip only that test (`it.skip`, or `tags: ['!test']` on a story) with a comment that links an open issue labelled `area: typescript` and names a deadline, at most two weeks out: `// Quarantined: <issue URL>, fix by YYYY-MM-DD.` At the deadline the test is fixed, or deleted with its coverage replaced; it is never left skipped.
- **Reproduce under load before fixing, and again after.** CI runners are slower than a laptop, so make the local run slow:
  - one package, one file, `--maxWorkers=2` (or `--maxWorkers=1 --no-file-parallelism`), in a loop of 20 runs;
  - at low priority: `nice -n 19` anywhere, `taskpolicy -b` on macOS, or next to a full suite of another package;
  - with the suspected timing injected: hold a promise on a deferred, delay a response or a store answer, or reorder the step the test assumes has finished (a popup's close before the next focus). A fix counts when the injected timing fails without it and passes with it, and the loop of 20 passes.

## CI

`.github/workflows/ci.yml` runs on every pull request. Its `scope` job (`.github/scripts/ci-scope.mjs`) decides which jobs run: Kotlin, Gradle, app and prose paths skip it, and unknown paths run everything. `ci-gate` is the merge signal; it also covers `workflow-lint`, which runs actionlint whenever any workflow changes. When you add a directory, classify it in `ci-scope.mjs` and cover it in `ci-scope.test.mjs`. The apps have jobs of their own in the same workflow: `ops-console`, `catalog-console`, `insights-console` and `eshop-web`, and the end-to-end jobs `ops-console-e2e`, `catalog-console-e2e` and `eshop-web-e2e`.
