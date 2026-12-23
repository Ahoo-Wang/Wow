# `@ahoo-wang/wow-view-engine`

Views over Wow data as configuration: what data there is, is defined in code; how someone looks at it is saved as data and drawn as records, analyses and dashboards. Workspace, public surface and flaky tests are in [typescript/AGENTS.md](../AGENTS.md).

The design wins over this file. Start at [docs/design/README.md](docs/design/README.md), which gives a page to each layer, and change the page in the same pull request as the behaviour it describes. What a file is for, and why it is as it is, is in its own doc comments: keep them true.

## Project structure

- `src/model` holds types and constants, `src/filter` the filter tree and the field kinds. On them stand the pure kernels `src/record`, `src/analysis` and `src/dashboard`, and `src/capabilities`, which reads what a source can do.
- `src/store` is the `ViewStore` port, with an implementation in memory. `src/runtime` runs what the kernels decide and holds the state of an open view.
- `src/react` holds the hooks, `src/ui` the default look: `kit/` under every feature folder, the shells at its root, the words in `messages/`, the theme's registry in `theme/`. `src/styles` and `src/themes` are the style sheets.
- `src/testing`, `src/react-router` and `src/spi.ts` are entries of their own: for a host's tests, for its router, and for companion packages.
- Beside `src`: `theme-check/` is the package's command, `examples/` what the documents quote, `test/fixtures/` what the suites share, and `test/conformance/` what every `ViewStore` has to pass. The stories and their gates are in [storybook](../storybook/README.md#本地门禁).

A folder imports only what is named before it, and the kernels not each other. From `src/model` to `src/runtime` nothing knows React or the DOM. `test/architecture.test.ts` and `tsconfig.headless.json` hold this and give the reasons; a new edge is a change of the design.

## What must stay true

- **More is public than the exports.** Hosts reword by message key, branch on issue codes, style by the `--fve-*` variables and attributes that the theming guide lists under [What is public](../../documentation/docs/en/typescript/view-engine/theming.md#what-is-public), run `wow-view-engine theme-check` and implement `ViewStore`. Renaming or narrowing any of these is a break. What a host implements (`ViewStore`, `RuntimeEnvironment`, a field kind) may gain optional members only.
- **Stored views are read as they are.** Nothing migrates a config when it is read, and none is guessed at: an unknown value is refused with its own issue code and stays stored as it was, and an unknown member is carried through a save. So a new member is optional, and left out it means what a view does today. [model.md](docs/design/model.md) has the whole rule.
- **A stored config is data nobody checked.** Whatever is wrong with it becomes an `Issue` at its path, never a `TypeError`. A condition without a value yet is no error: somebody is still typing.
- **The kernels read no clock and ask no network.** The moment comes in as `ctx.now`; with a clock of its own, a kernel would answer the same question twice in two ways.
- **A render subscribes to what changes by itself.** The bundle is built with the React Compiler, which caches what a render reads: the clock, the write ledger and the reference labels are never read while rendering, but through `useReadingDay`, `useCalendarYear`, `usePendingWrites` and `useReferenceLabels`.
- `src/testing` answers queries as the server does. When `FilterSemantics` or the aggregation cases of the query TCK change in Kotlin, copy the change into `test/testingFilterSemantics.test.ts` and `test/testingAggregationTck.test.ts`: only a case of `FilterSemantics` that comes or goes turns a test red.
- A change of the `ViewStore` port also changes `test/conformance/viewStoreConformance.ts`, `MemoryViewStore`, `wow-view-store` and `typescript/integration-test`.

## User interface

- Read the Skill [`shadcn`](../../.agents/skills/shadcn/SKILL.md) with its `rules/` before you touch `src/ui`; its rules are this package's. Where you set one aside for a reason, say so at that place and in `docs/design/ui/`, or the next session puts it back.
- Tailwind classes carry the prefix `fve:`. Without it a class compiles to nothing, and no error says so until the tests run.
- `src/ui/components` and `src/ui/lib` are vendored. Add or update one with the pinned CLI, never by hand: `pnpm exec shadcn add <name>` in this package, for an update first with `--diff`. Extend it in a wrapper under `src/ui/kit`. A change in the vendored file itself is the last resort: mark it there with `Local change, kept across`, since the next update would drop it.

## Tests

- **Assert what a class means, not how it is spelled.** jsdom loads no style sheet, so a `className` proves nothing about the screen and breaks when a colour moves. Read the state from the element: a role, a name, `aria-*`, `data-*`; where it says nothing, add the attribute. Where the class itself is the contract, write `surviving class assertion` beside it, with the reason. What only pixels show is a story's to measure.
- Wait for what happens, not for time: `deferred` and `nextTask` (`test/fixtures.ts`), `settle` (`test/fixtures/ui.tsx`), `tracked` with `landed` (`test/fixtures/writes.ts`). Look in `test/fixtures/` before you build a definition, a controller or a harness of your own.

Some lists are written by commands. After a change you mean, run with `pnpm --filter @ahoo-wang/wow-view-engine`:

| Changed                                                                  | Run                                                                                                  |
| ------------------------------------------------------------------------ | ---------------------------------------------------------------------------------------------------- |
| An export, a message key, an issue code, the command                     | `exec vitest run test/publicSurface.test.ts -u`, then `reference:docs` for the tables of issue codes |
| A signature, or the first sentence of a public doc comment               | `test:api -u` after a build; then correct the signature on the reference pages, in both languages    |
| A theme variable (`src/ui/theme/tokens.ts`, its words in `theme-check/`) | `theme:docs`, for the tables of the theming guide                                                    |
| What a preset resolves to (`test/snapshots/resolvedTokens.json`)         | `exec vitest run test/themeSnapshot.test.ts -u`, and name the values that moved in the pull request  |
| Only documents                                                           | `test:docs`                                                                                          |
