# TypeScript packages

For whoever changes `typescript/`, the pnpm workspace or one of the web apps (the consoles, the eShop). The commands are in the root [AGENTS.md](../AGENTS.md#build-and-test); reviews, and what to do when CI is red, in [CONTRIBUTING.md](../CONTRIBUTING.md); publishing to npm in [RELEASING.md](RELEASING.md). Each published package has an `AGENTS.md` of its own: open it too. `storybook/` and `integration-test/` are never published; how to work there is in their READMEs.

## Workspace

- **Packages read each other's `dist/`, not their sources.** Build what a package stands on before you test, type-check or lint it: `pnpm --filter <package>... build`, with the three dots. A missing `dist` fails; a stale one passes against yesterday's code, so build again after each change underneath.
- A version is written once, in the catalog of `pnpm-workspace.yaml`, and used as `catalog:`. The range of an outside peer is a promise to users: it comes from `catalog:peers` and is only ever widened. A package of the workspace is `workspace:*`, but `workspace:~` as a peer: npm then gets `~x.y.z`, where `*` would pin users to one patch. A package declares what it imports. Never set `shamefully-hoist` to reach what it does not declare: it would be missing where a user installs it.
- **A peer is only what the built code loads or a public declaration names.** What is imported for its types alone and leaves no trace in the build is a dev dependency, and a dependency's own peer is not repeated. `wow-generator` is the one exception: its build loads none of its peers. They are what the generated code imports, and the one on `wow-client` holds that to the generator's version.
- No CI job installs the oldest React or React Router we accept. When you use something newer than that, or upgrade a dependency with a React range of its own, run the [smoke test](RELEASING.md#peer-ranges) by hand. If it fails, the lower bound goes up, which only an `x.Y.0` may do.
- After a change to a `package.json`, an entry point or the build, run `node .github/scripts/package-check.mjs` on the built packages: it installs and compiles them as a user does, which no unit test sees.

## What users build on

- `test/surface/*.txt` lists every public name and `test/api/*.api.md` every signature; `wow-generator` has the names alone, so name a changed signature of its API in the pull request yourself. An export written for a neighbouring file does not belong there. When you mean a change, accept it, so that the review sees it as lines:

  ```bash
  pnpm --filter <package> exec vitest run test/publicSurface.test.ts -u
  pnpm --filter <package> test:api -u   # after a build
  ```

- What may break, and when, is in the [principles](../documentation/designs/principles.md), article ten. What may still change in a minor carries `@experimental` in its doc comment, a member on the member itself; `pnpm docs:reference` lists them for users. `pnpm check:docs-reference` reads every entry's public names from `test/surface/*.txt` and fails when a public export is neither `@experimental` nor listed in `.github/scripts/typescript-frozen-api.json`, when an export mirrors an `@ExperimentalWowApi` Kotlin declaration without `@experimental`, or when a frozen export or member refers to an `@experimental` type (across entries or within its own entry).
- **No compatibility layer.** Until 10.0.0, change the shape and its callers in this repository together, and leave no alias, shim, `V2` name or `@deprecated`. From then on a stable name that has a successor is marked `@deprecated` and stays until the next major. The check for this reads only Kotlin.
- **Size ceilings** (`scripts/size-budget.json`) catch a dependency bundled by mistake or a chunk that stopped being lazy. Size is not a goal: function comes first. For growth you mean, set the ceiling 15 to 20% above what is measured, with the reason.

## Code

- Every file written by hand opens with the Apache 2.0 header; no check says so for TypeScript.
- **The server judges a query.** Do not write its rules a second time on the client side: check the shape of the JSON, your own safety limits, and that no confidential, masked or incomparable field is asked for. For the rest, show what the server answers (`ProblemDetails.violations`). What the builders of `wow-client` refuse themselves is held to the server by its conformance register.
- **Before you write or review shadcn or Base UI components**, here or in a web app, read the Skill [`shadcn`](../.agents/skills/shadcn/SKILL.md). Use an existing component and its tokens before you write one.

## Flaky tests

What a test that fails once asks for is in [CONTRIBUTING.md](../CONTRIBUTING.md#when-ci-fails). Here also:

- No `retry` for Vitest or the Storybook runner: a retry that passes hides the failure it retried.
- CI is slower than your machine, so make yours slow: one file with `--maxWorkers=1`, under `nice -n 19` (on macOS also `taskpolicy -b`), twenty times in a row. Then force the order you suspect by holding a promise or an answer back. The fix counts when the forced order fails without it and passes with it; the pull request says what the cause was.
- When the cause cannot be fixed at once, skip that one test (`it.skip`; on a story `tags: ['!test']`) under the comment `// Quarantined: <issue URL>, fix by YYYY-MM-DD.`, at most two weeks ahead. On that day it is fixed, or deleted and its coverage replaced.
