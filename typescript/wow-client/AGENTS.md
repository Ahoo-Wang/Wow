# `@ahoo-wang/wow-client`

The client of a Wow service's routes, and the query DSL. Workspace, public surface and flaky tests are in [typescript/AGENTS.md](../AGENTS.md); the routes and the Manifest in [05](../../documentation/designs/05-read-and-contract.md), the wire formats in [08](../../documentation/designs/08-data-protocols.md). `wow-react`, `wow-view-engine`, `wow-view-store`, `wow-ai-tools`, `wow-generator` (it reads the Manifest through these types, and leaves a member it does not know out without a word) and the code it writes for users all build on this package: a changed signature changes them in the same pull request.

## The server decides what goes on the wire

- Nothing on the wire changes here without the server's route, and `test/golden/dsl-wire.json` holds the JSON of every builder. To accept a change you mean: `pnpm --filter @ahoo-wang/wow-client exec vitest run test/dslWire.test.ts -u`.
- **A rule the server enforces on a query by throwing gets an entry in the register `test/dsl/conformance/` in the same change**, whichever side you change: mirrored by the builders, impossible by their shape, or left to the server, with the reason. The test checks the entries that are there, against the messages in Kotlin too; it cannot see one that is missing.
- **An enumeration written by hand here goes into both lists**, the one in `test/wireNames.test.ts` and the one in `TypeScriptWireNamesTest` of `:api`. Nothing notices one that is in neither, and a page then compares with a spelling the server never writes.
- `src/manifestTypes.ts` and `src/frameworkErrors.ts` are generated, and so is the JSON in `test/fixtures/` that a `TypeScript…Test` in Kotlin writes. Never edit them: the head of the file, or of the test that reads or writes it, names the command.

## Entries

- `/dsl` and `/spi` carry no HTTP code, `/errors` no client, `/testing` no test runner, and the entries only re-export. `layerBoundaries` in `eslint.config.js` holds the directions; a new edge changes the design, so say why in the pull request.
- Nothing here is `@experimental` but `/spi`, the dataset and aggregation queries included: from 10.0.0 on every other signature stays until the next major.
- `/spi` holds what the companion packages of this repository share and hosts do not need. Every export of it is `@experimental` (`experimentalEntries` in `.github/scripts/typescript-frozen-api.json`), and no other entry exports it or names it in a signature.
