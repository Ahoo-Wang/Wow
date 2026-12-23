# `@ahoo-wang/wow-generator`

The CLI and API that write typed clients from a Wow Manifest, and models and API clients from any OpenAPI 3 document. Workspace, public surface and flaky tests are in [typescript/AGENTS.md](../AGENTS.md). Read the sections of [the design](docs/design/architecture.md) your change touches: 2 the layers and one run, 3 the public surface, 4 the tests and their helpers, 5 the speed and how to measure it, 6 the Manifest.

## The generated code is a public surface

Users commit it, and a new version of the generator rewrites it in their repository. The CLI's options and exit codes, the configuration file and `.wow-generator.json` are public as well.

- **A change that is not about the output keeps every byte of it.** The goldens in `expected/` hold that. When you mean a change, accept it and list the changed files in the pull request, since a user meets each of them in a diff. Build first (`pnpm --filter @ahoo-wang/wow-generator build`): the determinism test and everything that generates a committed client run `dist/cli.js`, and a stale one keeps the old output without a word.

  | Golden                      | Accept with                                                                                     |
  | --------------------------- | ----------------------------------------------------------------------------------------------- |
  | `eshop-manifest/`           | `UPDATE_SNAPSHOTS=true pnpm --filter @ahoo-wang/wow-generator test`                             |
  | `openai-spec/`, `warnings/` | `pnpm --filter @ahoo-wang/wow-generator exec vitest run test/goldens/openaiDocument.test.ts -u` |
  | `type-resolver.json`        | `pnpm --filter @ahoo-wang/wow-generator exec vitest run test/types/typeResolver.test.ts -u`     |

- The clients committed in this repository change with it: generate again every `src/generated/` in `examples/eshop/web`, `platform/ops/console`, `platform/analytics/catalog/console` and `typescript/wow-view-store`.
- The output depends on the document and the configuration alone: not on the machine, its locale, the working directory or what the output directory resolves. Sort names with `compareNames`.
- The decorators written for an OpenAPI document are those of `@ahoo-wang/fetcher-decorator`: follow that package, do not invent any.

## Inside

- **Decide first, then write.** Reading and analysis turn the document into plain data. An emitter then hands whole declarations to its `ModuleBuilder` and never changes a ts-morph `SourceFile` itself: each change parses the whole file again, which made a large document take 200 seconds instead of one.
- **A stage returns its warnings; only the pipeline logs them.** One that logs its own is missing from `GenerationResult.warnings`, and `--strict` lets it pass.
- What the user can put right is a `GeneratorError` of the fitting kind, in one line that says what and where. A plain `Error` means a defect of the generator.
- No barrel files: import the module itself. A barrel once tied unrelated modules into a cycle.
- A test does not make a ts-morph project or a `ts.createProgram` of its own: each parses TypeScript's library first, and coverage makes that five times slower. The helpers in `test/support/` share one. Run the suite with `--maxWorkers=2` on a machine you share.
