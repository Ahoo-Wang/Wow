# AGENTS.md — @ahoo-wang/wow-generator

<!-- This file provides coding agents with context about this package. -->

## Build & Run Commands

```bash
# Build this package
pnpm --filter @ahoo-wang/wow-generator build

# Run tests
pnpm --filter @ahoo-wang/wow-generator test

# Type-check src and every test file (`test` runs it after vitest)
pnpm --filter @ahoo-wang/wow-generator test:type

# Run a single test file
pnpm --filter @ahoo-wang/wow-generator exec vitest run --maxWorkers=2 test/pipeline/codeGenerator.test.ts

# Accept a change to the public surface
pnpm --filter @ahoo-wang/wow-generator exec vitest run test/publicSurface.test.ts -u

# Lint
pnpm --filter @ahoo-wang/wow-generator lint

# Clean
pnpm --filter @ahoo-wang/wow-generator clean

# Run CLI (after build)
node dist/cli.js generate -i <manifest-or-openapi> -o <output-dir>
```

## Testing

- Vitest with `globals: true` and `@vitest/coverage-v8`; `--testTimeout=15000`. Always pass `--maxWorkers=2`
  locally. Coverage thresholds (statements / branches / functions / lines): 97 / 92.5 / 98.5 / 98.
- Tests live in `test/`, grouped by the behaviour they hold, not by the class that implements it:

| Directory                     | Holds                                                                                                   |
| ----------------------------- | ------------------------------------------------------------------------------------------------------- |
| `test/goldens/`               | Generated output byte for byte: the eShop Manifests, the OpenAI document, determinism across locales    |
| `test/probes/`                | A small document through the CLI into a cold directory, then `tsc --strict` or a real run               |
| `test/models/`                | What a generated model's types admit, checked by type-checking assignments against them                 |
| `test/analysis/`              | The `GenerationModel` a document yields: names, files, parameter order, body and return kinds, warnings |
| `test/emitters/`              | The code each emitter writes for a document                                                             |
| `test/output/`                | `OutputStore`, and regenerating over earlier output on disk                                             |
| `test/cli/`, `test/pipeline/` | The CLI (options, exit codes, Ctrl-C) and `CodeGenerator` end to end                                    |
| the rest                      | The leaf modules they are named after (`openapi/`, `naming/`, `input/`, `types/`, `emit/`, …)           |

- `test/support/` builds documents (`specs.ts`), runs the analysis and the emitters in memory
  (`emission.ts`), writes and type-checks models (`models.ts`), and generates through the CLI (`generation.ts`,
  `probes.ts`).
- Coverage instruments TypeScript's own compiler as it runs, about five times slower. A new ts-morph project
  or `ts.createProgram` parses `lib.dom.d.ts` and the `node_modules` declarations first, so a test that builds
  one per check spends nearly all its time parsing: `models.ts` keeps one in-memory project per test file,
  `generateCold` generates into one shared project, and `typeCheck` caches library declarations. Keep new
  tests on these helpers, and keep a file at a few seconds so the files spread over the workers.

## Public surface

`src/index.ts` is the only code entry, and it only re-exports: the programmatic API (`CodeGenerator`, its
options and result, the loggers, `GeneratorError` and `EXIT_CODES`). The public types live in `src/api/`,
which imports nothing else from the package; `CodeGenerator` lives in `src/pipeline/codeGenerator.ts`. Its
exports are listed name by name in `test/surface/root.txt`, which `test/publicSurface.test.ts` writes from
the source; a new export, or a removed one, changes the list, and the change is made on purpose with `-u`
and called out in the PR. The build runs `scripts/verify-package.mjs`, which holds the built ES module
entry (resolved to the same file under both `import` and `require`) to the same list, checks the `bin` files exist, that the declarations reachable from the
entry import neither `ts-morph` nor `@ahoo-wang/fetcher-openapi`, that no built file loads an `@ahoo-wang`
package, that no declaration map ships, that no file under `dist` holds `devDependencies`, `catalog:` or
`workspace:`, and that the CLI of the packed tarball, unpacked in a temporary directory, prints package.json's
version for `--version`. The CLI takes that version from `src/version.ts`, which the build's `define` fills from
package.json; never import package.json from the source, which would bundle the whole manifest. Anything else under `src/` is internal: do not export it from
`src/index.ts`.

- `CodeGenerator` takes only its options. The package hands it more under symbols it does not export, the
  `Seams` of `src/pipeline/seams.ts`: `PROJECT_SEAM`, a ts-morph project to write into (tests use
  `createCodeGenerator(options, project)` from `test/support/generation.ts`), and `SIGNAL_SEAM`, the
  `AbortSignal` the CLI aborts on Ctrl-C.
- A `Logger` has four required methods, `debug`, `info`, `warn` and `error`. Details go to `debug`, the
  outcome of a run to `info`. Only the pipeline logs warnings: every stage returns its warnings as lines,
  and `CodeGenerator` logs each one as it arrives and counts them for `GenerationResult.warnings`.
- A failure the user can act on is a `GeneratorError` of kind `input` (exit 2), `configuration` (3, an
  unreadable tsconfig too), `specification` (4) or `output` (5); a plain `Error` means a defect of the
  generator (exit 1). An interrupted run exits 130.

## Project Structure

The design, `docs/design/architecture.md`, explains the layers and why; this is the layout.

```
src/
  index.ts                    — Public re-exports only
  cli.ts                      — CLI entry point: runs cli/program.ts on the process's arguments
  version.ts                  — VERSION, package.json's version injected by the build (`define` in vite.config.ts)
  api/                        — Public types and values; imports nothing else from the package
    options.ts                — GeneratorOptions, GenerationResult, SchemaDocs
    configuration.ts          — GeneratorConfiguration, ApiClientConfiguration, DEFAULT_CONFIG_PATH
    logger.ts                 — Logger, ConsoleLogger, SilentLogger, LogLevel
    errors.ts                 — GeneratorError, GeneratorErrorKind, EXIT_CODES
  cli/
    program.ts                — setupCLI: the commander program; runCLI: a usage error exits 2, --help/--version 0
    runGenerate.ts            — runGenerate: options, exit codes; generateAction: Ctrl-C aborts the run
  pipeline/
    codeGenerator.ts          — CodeGenerator: configuration, document (a Manifest or OpenAPI), analysis, emit, finish, commit
    seams.ts                  — PROJECT_SEAM, SIGNAL_SEAM, Seams, SeamOptions
  input/                      — Loading: file and http resources, JSON/YAML, the configuration (warnings returned)
  manifest/                   — A Wow V10 Manifest: reading and checking it (document.ts); Manifest → ManifestModel and its types (analyze.ts); no ts-morph
    model.ts                  — ManifestModel and its parts, which the emitters read
    analyze.ts                — analyzeManifest(): which types each context declares, the model and its warnings
    equalTypes.ts             — mergeEqualTypes(): definitions of one simple name that say the same are one type
    typeNames.ts              — How a $defs key names a type, qualified as far as a clash needs
    schemaTypes.ts            — SchemaTypes: $defs names, JSON Schema → type text, reference closure, state fields
    aggregates.ts             — An aggregate's model: commands, lifecycle, access, events, state, exact numbers
    serviceRoutes.ts          — A service route's model
    textNumbers.ts            — Exact-number marks of a schema
  openapi/                    — Reading the document: OpenApiDocument (endpoints listed once), components, references, operations, responses, schemas
  naming/                     — Identifiers and cases (naming.ts); the en-US order of names (order.ts); ModelInfo; file layout and combinePaths (paths.ts)
  analysis/                   — OpenAPI document + configuration → GenerationModel, as plain data; no ts-morph
    model.ts                  — GenerationModel and its parts: models, API clients
    analyze.ts                — analyze(): the model and its warnings
    models.ts                 — Models: which schemas, which files, name collisions
    apiClients.ts             — API clients: tags, method names, parameters, bodies, returns
    modelInfo.ts              — How a component key names a model
    clientNames.ts            — Method and parameter names
  types/
    typeResolver.ts           — Schema → type text and the imports it needs, as pure functions (no module writes)
    typeContext.ts            — Where a type is written: the document's context, the scope, the imports a type needs
    indexSignature.ts         — When properties beside additionalProperties need the intersection form
    literalTypes.ts           — A JSON value as a literal type
  emit/                       — The writing kit: ModuleBuilder, ImportRegistry, import specifiers, JSDoc text
  emitters/                   — GenerationModel → module statements: models, API clients, index files; manifestClients.ts writes a ManifestModel's clients on @ahoo-wang/wow-client
    manifestClients.ts        — emitManifestGeneration: every file a ManifestModel generates, in order
    manifest/                 — One module per generated file: typeDeclarations (types.ts), contract, routing (manifest.ts), serviceRoutes (routes.ts), contextClient (client.ts), aggregate, commandClient, queryClient, textNumbers
      generatedModule.ts      — The shape every generated module shares: the client's entries, doc comments, statements, type unions, type imports
  finalize/
    finalize.ts               — finalizeSourceFiles: format, organize and type imports, verify, add the header
    typeOnlyImports.ts        — Rewrites imports of types to `import type`
    verification.ts           — Checks the output compiles before anything is written
  output/
    outputStore.ts            — OutputStore: one run's output — manifest, ownership, path guard, writing, removing stale files
```

Dependencies point one way. `eslint.config.js` holds it: `import-x/no-cycle` rejects a value import that
closes a loop, `import-x/no-restricted-paths` keeps each layer from importing anything above it, types
included (`api/` → `naming/` → `openapi/` → `analysis/`; `api/` → `naming/` → `manifest/`; `emit/` →
`types/` → `emitters/`, which read `analysis/` and `manifest/`), and only the entries reach `pipeline/` or `cli/`.
`no-restricted-imports` keeps ts-morph out of `api/`, `input/`, `naming/`, `openapi/`, `analysis/` and
`manifest/`. There are no barrel files: import
the module itself. Sort names with `compareNames` from `naming/order.ts`, never `localeCompare`, whose order
follows the machine's locale.

A run decides everything first, then writes: `analyze()` returns the `GenerationModel` (every name, file,
parameter, body and return kind, as data), and `emitGeneration()` describes each file to its `ModuleBuilder`
in the order the files have always been written, resolving schemas to types as it goes, so the imports of a
module and the aliases a clash gives them come out the same. Emitters never change a ts-morph `SourceFile`
while they work: ts-morph re-parses the whole file on every change, which made a large document quadratic.
They add declarations as ts-morph structures (members and `docs` included) and imports to the module's
`ImportRegistry`; the pipeline writes every module once (`ModuleSet.build`) before the index files and
finishing. `test/emit/moduleBuilder.test.ts` holds that writing a module once gives the same text as adding
its statements one at a time.

### Key Concepts

- **CodeGenerator**: Main class that orchestrates code generation from a Manifest or an OpenAPI document
- **GenerationModel**: What an OpenAPI document generates, decided before anything is written (`analysis/model.ts`)
- **OutputStore**: One run's output directory: manifest `.wow-generator.json`, owned files, stale files
- **Wow Manifest**: An input with a numeric `format` and a `contexts` array (`GET /wow/manifest`, or the build's `manifest.json`) generates typed clients on `@ahoo-wang/wow-client` (design §6)
- **OpenAPI 3.x**: Any other JSON/YAML/URL document generates its models and API clients, read as plain OpenAPI with no Wow conventions
- **ts-morph**: Used for TypeScript AST manipulation and code generation
- **commander**: CLI framework for the `wow-generator` command
- **Generation modes**: the Manifest's typed clients; an OpenAPI document's API client classes and model types
- **Decorator output**: Generates `@api`, `@get`, `@post` etc. decorated classes

## Dependencies

- `@ahoo-wang/fetcher` — core HTTP client types
- `@ahoo-wang/fetcher-eventstream` — event stream types; an optional peer: only the OpenAPI clients import it
- `@ahoo-wang/fetcher-decorator` — decorator type references; an optional peer: only the OpenAPI clients import it
- `@ahoo-wang/fetcher-openapi` — OpenAPI type definitions; a devDependency, not a peer: the source only
  `import type`s it, so nothing of it survives the build
- `@ahoo-wang/wow-client` — what the Manifest's clients import
- `ts-morph` — TypeScript AST manipulation
- `commander` — CLI framework
- `yaml` — YAML parsing

## Goldens And Timing

Generated code is a public surface, so a change that is meant to keep it must keep every byte. These goldens hold it:

| Golden                                     | Held by                                  | Covers                                                                                                                                    | Accept an intentional change                                                                    |
| ------------------------------------------ | ---------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| `expected/openai-spec/.wow-generator.json` | `test/goldens/openaiDocument.test.ts`    | `test/openai.spec.yml` (873 schemas, not Wow): the SHA-256 of every file, in the manifest's format; a failure names the files that differ | `pnpm --filter @ahoo-wang/wow-generator exec vitest run test/goldens/openaiDocument.test.ts -u` |
| `expected/warnings/openai-spec.txt`        | `test/goldens/openaiDocument.test.ts`    | The warnings of the OpenAI document, word for word                                                                                        | `vitest run -u` on the suite                                                                    |
| `expected/type-resolver.json`              | `test/types/typeResolver.test.ts`        | The text and imports `types/typeResolver.ts` gives each case of `test/types/typeResolverCases.ts`                                         | `vitest run test/types/typeResolver.test.ts -u`                                                 |
| `expected/eshop-manifest/<service>/`       | `test/goldens/manifestDocuments.test.ts` | The clients the eShop Manifests (`test/manifests/`) generate, file by file; type-checked and run against a stub fetch                     | `UPDATE_SNAPSHOTS=true pnpm --filter @ahoo-wang/wow-generator test`                             |

`test/goldens/determinism.test.ts` runs the built CLI (build first) under `tr_TR.UTF-8` and `en_US.UTF-8`, from
two working directories, and holds the output to `expected/eshop-manifest/ordering/` and to itself: the output must not depend
on the locale or the working directory.

All the goldens run in the default `test`, in CI too: the OpenAI document generates in about a second. A pull
request that changes a golden on purpose lists the files that changed.

`pnpm --filter @ahoo-wang/wow-generator bench [spec ...]` (after `build`) times a generation phase by phase, with
CPU and peak memory; without specs it times the eShop ordering Manifest and the OpenAI document. It is not run in CI. The baseline
and the numbers after each refactor batch are in section 5 of `docs/design/architecture.md`.

## Code Style

- TypeScript strict mode
- Apache 2.0 license headers
- Prettier: single quotes, trailing commas, semicolons, 80 char width
- Generated code should follow the same style conventions

## Git Workflow

- Conventional commits: `feat(generator):`, `fix(generator):`, `test(generator):`
- Version follows `version` in the repository root `gradle.properties`

## Boundaries

- ✅ Adding new code generation templates
- ✅ Adding new OpenAPI schema type support
- ✅ Adding new CLI options
- ✅ Writing new tests
- ⚠️ Changing generated code format — may break consumer codebases
- ⚠️ Modifying ts-morph usage — complex, test thoroughly
- ⚠️ Changing Wow CQRS generation — affects Wow microservice consumers
- 🚫 Breaking CLI command interface without major version bump
- 🚫 Removing existing generator output formats
- 🚫 Changing the decorator output format (must match @ahoo-wang/fetcher-decorator)
