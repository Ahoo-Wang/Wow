# `@ahoo-wang/wow-generator`

[![npm version](https://img.shields.io/npm/v/@ahoo-wang/wow-generator.svg)](https://www.npmjs.com/package/@ahoo-wang/wow-generator)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
[![Docs](https://img.shields.io/badge/docs-wow.ahoo.me-4f46e5.svg)](https://wow.ahoo.me/typescript/generate)

**Zero hand-maintained DTOs, zero silent API drift.** Point `wow-generator` at a Wow service's committed Manifest (`manifest/baseline.json`) to generate typed command, query, state and route clients with exact-number serialization, domain error codes and cross-context wait hops—and guard frontend/backend parity in CI with `--check`. Also generates TypeScript models and Fetcher decorator clients from any OpenAPI 3 document.

## From a Wow Manifest

A Wow service describes its bounded context, aggregates, commands, events and
state in its Manifest (`GET /wow/manifest`, or the `manifest/baseline.json` a
service commits). The generator turns it into one client per aggregate on
`@ahoo-wang/wow-client`:

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream @ahoo-wang/wow-client
pnpm add -D @ahoo-wang/wow-generator typescript
curl -s http://localhost:8080/wow/manifest > manifest.json
pnpm exec wow-generator generate \
  --input ./manifest.json \
  --output ./src/generated
```

For each bounded context it writes `types.ts` (the command, event and state
types of the Manifest's schemas), `contract.ts` (`<Context>Contract`: its name,
error codes and aggregates, and its wait hops), `manifest.ts`
(`<Context>Manifest`: the routes its clients send by, so they fetch no Manifest),
`client.ts` (`<Context>Client`: its `CommandClient` and every aggregate's
clients), `routes.ts` (`<Context>Routes`, when the context has service routes),
and `schemas.ts` (`<Context>Schemas` and typed `$defs` enum helpers, with
`--emit-schemas`); and for each aggregate:

- `aggregate.ts`: the aggregate's descriptor, its state fields and its event
  union;
- `commandClient.ts`: `<Aggregate>CommandClient`, a method per command and a
  `…Stream` twin that answers one result per hop of the wait; an internal
  command (`"internal": true`), which the public port does not serve, has none;
- `queryClient.ts`: `<Aggregate>SnapshotQueryClient`,
  `<Aggregate>EventQueryClient` and `<Aggregate>StateClient`.

<!-- typecheck-generated: examples/eshop/web/src/generated/basket -->

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { filter } from '@ahoo-wang/wow-client/dsl';
import { EshopBasketClient } from './generated/index.js';

const fetcher = new Fetcher({ baseURL: 'http://localhost:8080' });
const { basket } = new EshopBasketClient({ fetcher });

// The basket's id is its buyer's: the caller's own, by no id.
await basket.commands.addBasketItemOwn({
  productId: 'p-1',
  quantity: 2,
  unitPrice: '10.00',
});
const page = await basket.snapshots.paged({ filter: filter.matchAll() });
console.log(page.total);
```

`--strict` fails a run that logged a warning, which a CI step that regenerates
the clients from a service's committed Manifest wants. `--check` writes nothing
and exits with code 6, listing the files, when the committed output differs
from what the run would write.

### Several services in one barrel

Each service generates into a directory of its own. Since schema revision 3,
every class, enum and union is emitted as a top-level `$defs` entry under its
type's name even when only one property uses it (where a single-use type was
previously written inline), so two services often both export a `Status` or a
`Money`, and a barrel that re-exports both services fails to compile with
`TS2308`. Generate each service with `--namespace-exports`
(`namespaceExports: true` in `CodeGenerator`), and its root `index.ts`
re-exports each bounded context under its name, as
`export * as EshopOrdering from './eshop-ordering/index.js'`:

<!-- typecheck: skip — illustrates a consumer barrel over two services generated with --namespace-exports -->

```ts
// src/generated/index.ts, written by hand over the two services' directories
export * from './ordering/index.js';
export * from './payment/index.js';
```

<!-- typecheck: skip — uses two services generated with --namespace-exports -->

```ts
import { EshopOrdering, EshopPayment } from './generated/index.js';

const order: EshopOrdering.OrderStatus = 'SHIPPED';
const payment: EshopPayment.PaymentStatus = 'SUCCEEDED';
```

Two contexts of one Manifest whose names give one namespace (`a-1` and `a1`,
both `A1`) are numbered by directory: `A1` and `A12`. A type that several
contexts of one Manifest reach is declared in, and exported under, the first of
them only. The `index.ts` of each context stays flat, and so does the root one
without the option.

### Enum labels checked at compile time

Since schema revision 3 lifts every enum to a `$defs` entry, old dotted
`Aggregate.field` enum keys became `$defs` keys. `--emit-schemas`
(`emitSchemas: true`) writes `schemas.ts` for each context: `<Context>Schemas`,
the JSON Schemas of its Manifest, and the names that type its enums by their
`$defs` keys. They replace the wording keys of the removed
`<context>/enums.ts`:

- `<Context>EnumDefKeys`: every key of `<Context>Schemas.$defs` that is an enum;
- `<Context>EnumDefKey`: the union of those keys;
- `<Context>EnumValue<K>`: the strings and numbers the enum `K` lists.

A label map typed by them fails to compile when an enum or a value is missing,
renamed or unknown, an old `Aggregate.field` key among them:

<!-- typecheck: skip — uses ordering schemas generated with --emit-schemas -->

```ts
import type {
  EshopOrderingEnumDefKey,
  EshopOrderingEnumValue,
} from './generated/ordering/eshop-ordering/index.js';

const labels: {
  [K in EshopOrderingEnumDefKey]: Record<EshopOrderingEnumValue<K>, string>;
} = {
  'eshop-ordering.OrderStatus': {
    SUBMITTED: 'Submitted',
    AWAITING_VALIDATION: 'Awaiting validation',
    STOCK_CONFIRMED: 'Stock confirmed',
    PAID: 'Paid',
    SHIPPED: 'Shipped',
    CANCELLED: 'Cancelled',
  },
};
```

## From an OpenAPI document

Any OpenAPI 3 document, a service's own routes or a third-party API, generates
a model per component schema and a Fetcher decorator client per tag:

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-decorator \
  @ahoo-wang/fetcher-eventstream
pnpm add -D @ahoo-wang/wow-generator typescript
pnpm exec wow-generator generate \
  --input ./openapi.yaml \
  --output ./src/generated
```

Generated API clients are decorator classes, so the project that compiles them
needs `"experimentalDecorators": true` in its `tsconfig.json`. The document is
read as OpenAPI alone: schema keys, tags and path parameters mean what they say
in it, with no Wow conventions on top.

## Versions

What a minor release may change is on the page [Compatibility and Versions](https://wow.ahoo.me/typescript/compatibility#versions). Keep the Wow packages in an application on one minor with `save-prefix=~` or `--save-exact`, as [version ranges](https://wow.ahoo.me/typescript/compatibility#version-ranges) explains. `wow-client` has to be on the generator's minor version.

When packaging generated clients as a shared npm library consumed by multiple frontend applications, declare `@ahoo-wang/wow-client` in `peerDependencies` as a minor-compatible range — `>=10.0.0-rc.35 <10.1.0` during pre-releases, or `~10.0.0` after 10.0.0 GA — rather than pinning an exact version or using a caret range (`^10.0.0`, which would accept a minor other than the one the client was generated for). Pin exact versions of `@ahoo-wang/wow-generator` and `@ahoo-wang/wow-client` in `devDependencies` only so regeneration and compilation stay reproducible without causing unmet peer dependency warnings across frontend applications when upgrading Wow to a newer pre-release or patch release.

Node 22.12 or later is required, and TypeScript 6 or later: CI tests 6.0 through the latest 7.x. The package ships ES modules only; CommonJS code on Node.js 22.12+ can still load it through `require()`.

A successful run prints its warnings, if any, and one summary line:

```text
Generated 12 files into src/generated with wow-generator.config.json, 1 warning
```

## Options and exit codes

| Option                  | Meaning                                                                                                                               |
| ----------------------- | ------------------------------------------------------------------------------------------------------------------------------------- |
| `-i, --input <file>`    | Wow Manifest or OpenAPI 3.x document: a file path or http(s) URL (required)                                                           |
| `-o, --output <path>`   | Output directory, `src/generated` by default                                                                                          |
| `-c, --config <file>`   | Configuration file, `./wow-generator.config.json` by default                                                                          |
| `-H, --header <header>` | `Name: value` header for an http(s) input or configuration; repeatable                                                                |
| `--timeout <ms>`        | Abandon an http(s) fetch after this many milliseconds, 30000 by default                                                               |
| `--schema-docs <mode>`  | `summary` (default) or `full` (also embeds each model's JSON schema); applies to OpenAPI documents only and is ignored for a Manifest |
| `--emit-schemas`        | Also write `schemas.ts` per context: its JSON Schemas and typed enum keys; Manifest only                                              |
| `--namespace-exports`   | Re-export each context under its namespace in the root `index.ts` (`export * as <Context>`); Manifest only                            |
| `--strict`              | Exit with code 4 when the run logged a warning                                                                                        |
| `--check`               | Write nothing; exit with code 6, listing the files, when the output differs                                                           |
| `--verbose`             | Log every step with timestamps, and the stack trace of a failure                                                                      |
| `--quiet`               | Log only warnings and errors                                                                                                          |

An http(s) input fails on a response outside 2xx or when the timeout expires.
Swagger 2.0 documents are refused; convert them to OpenAPI 3 first.

| Exit code | Meaning                                                                                                                                                                      |
| --------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 0         | Generated; or `--help`, `help` or `--version` printed                                                                                                                        |
| 1         | Internal error; rerun with `--verbose` for the stack trace                                                                                                                   |
| 2         | Input or usage: unreadable, unfetchable, unsupported Manifest `format` or unknown `requires`, not OpenAPI 3.x; or an invalid or missing option, an unknown option or command |
| 3         | Configuration: cannot be read, parsed or validated                                                                                                                           |
| 4         | Specification: the document cannot be generated, or `--strict` and the run had warnings                                                                                      |
| 5         | Output: the manifest cannot be parsed or a newer generator wrote it, a path escapes the output, or a write or delete fails                                                   |
| 6         | Check: with `--check`, the output directory differs from what the run would write; the files are listed                                                                      |
| 130       | Interrupted (Ctrl-C)                                                                                                                                                         |

A failure prints one line naming what failed; `--verbose` adds the cause.

## Configuration

The configuration applies to the API clients of an OpenAPI document:

```json
{
  "apiClients": {
    "Catalog": {
      "ignorePathParameters": ["tenantId", "ownerId"],
      "methodNames": { "getCatalog_1": "getArchivedCatalog" }
    }
  }
}
```

The default config path is `./wow-generator.config.json`, resolved against
the working directory the CLI runs in. Only that default path is optional: when
no file is there the CLI generates with defaults. A path passed to
`--config` has to exist, and a configuration that cannot be read, cannot be
parsed, or declares an option with the wrong shape fails the run rather than
degrading to defaults. Options the generator does not read - a misspelled
`apiClient`, say - are warned about by name and ignored.

The summary line names the configuration it read, by its path relative to the
working directory, so a run answers "did my configuration take effect?" on its own. `--verbose` also
prints the settings it resolved to:

```text
[10:42:07] Configuration loaded from /work/app/wow-generator.config.json: apiClients=Catalog
```

If the summary names no configuration, the file never reached the generator -
check which directory the CLI ran in.

The generator records the files it wrote in `.wow-generator.json` at the root
of the output directory, so a later run removes the files it no longer
generates. Commit it with the output.

`ignorePathParameters` names the path parameters a tag's client leaves out,
because an interceptor fills them; none by default. `methodNames` names the
method of an operationId.

## Generated code

- Every file starts with `// Code generated by wow-generator. DO NOT EDIT.`.
  Relative imports end in `.js`, so the output compiles under `NodeNext` as
  well as `bundler`, and it is the same wherever it is written.
- An API method is named by `methodNames`, else `x-fetcher-method`, else the
  last segment of the operationId camel-cased (`catalog.get_item` →
  `getItem`). Adding an operation never renames a method; two operations of
  one client with the same name fail with exit code 4. So does a method named
  `constructor`, `apiMetadata`, `beforeExecute`, `afterExecute`,
  `requestExecutors`, `then`, `toString`, `valueOf`, `toJSON` or
  `toLocaleString`: the client holds the first two, the decorators call the
  next two on every request, `@ahoo-wang/fetcher-decorator` 5.x keeps its
  executors in `requestExecutors`, and the language calls the others on the
  client without naming them
  (`await client`, `String(client)`); `methodNames` gives the operation
  another name.
- `--schema-docs full` embeds each model's JSON schema in its doc comment for
  OpenAPI documents; the default is a summary. Ignored for a Manifest.

## Property optionality

Every property an OpenAPI schema declares is generated as required. A statically typed
service has no absent `int` or `boolean` to hand back, so a model full of `?`
describes its exporter rather than its wire format - exporters routinely drop
properties that carry a default value from `required`, and the resulting nulls
checks are noise.

Optionality that the document genuinely means is carried where it belongs:

- **Null** stays in the type. A nullable property generates `T | null`, so a
  value that may be absent is still impossible to forget.
- **API client bodies** are wrapped the same way: a JSON request body is
  `PartialBy<Model, 'field' | ...>` for the properties its schema leaves out of
  `required`.

One consequence is worth knowing: a non-nullable property that references its
own schema has no finite literal, since every level needs the next. A recursive
model that terminates declares its link nullable, which generates `T | null` and
constructs fine.

## Core capabilities

- Wow Manifest input: the typed command, query and state clients of every
  aggregate on `@ahoo-wang/wow-client`.
- Local JSON/YAML and HTTP(S) OpenAPI input: TypeScript models and decorator
  API clients grouped by tag, with typed path, query and header parameters and
  request bodies, required ones first.
- Recursive `index.ts` generation and ts-morph formatting.
- Programmatic `CodeGenerator` API with injectable logging, returning the files
  written and the warning count.

Regenerate after every contract change and compile the result before publishing.

## Documentation

- [Generate a client from a Wow Manifest](https://wow.ahoo.me/typescript/generate)
- [Keep clients in step in CI (`--check`)](https://wow.ahoo.me/typescript/generate#keep-the-clients-in-step)
- [Generate a client from any OpenAPI document](https://wow.ahoo.me/typescript/openapi-client)
- [wow-generator reference](https://wow.ahoo.me/reference/typescript/wow-generator/)
- [Compatibility and versions](https://wow.ahoo.me/typescript/compatibility)

[中文](./README.zh-CN.md) · [License](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
