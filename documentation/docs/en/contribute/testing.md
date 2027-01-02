---
title: Test Layers
description: The layers of Wow's own tests, unit, container, contract and end to end, which a change needs, and the CI gates a pull request passes.
---

# Test Layers

Every change to Wow comes with tests, at the narrowest layer that covers what changed. The JVM tests use JUnit Jupiter, MockK and FluentAssert (`.assert()`, not AssertJ's `assertThat()`).

## The layers

| Layer | Source set | Runs with | Needs |
| --- | --- | --- | --- |
| Unit | `src/test` | `<module>:test`, and `:check` for every module | Nothing outside the JVM |
| Container | `src/integrationTest` | `<module>:integrationTest`, and `:integrationTest` for every module that has the source set | Docker, through Testcontainers |
| Contract | A backend's container tests extending the TCK's specs | That backend's `integrationTest` | Docker |
| End to end | `examples/eshop/e2e` | `:eshop-e2e:integrationTest` | Docker: PostgreSQL, Kafka, ClickHouse |

`:check` runs every unit test, detekt, the ABI checks and `:architecture:test`, but no container test. A change to a storage adapter or a broker runs its module's container tests explicitly:

```bash
./gradlew :kernel:test
./gradlew :postgres:integrationTest --stacktrace
./gradlew :eshop-e2e:integrationTest --stacktrace
```

Only the layers a module registers in `build.gradle.kts` exist for it.

## Domain tests

A domain is tested with the test DSL, `:test-dsl` (artifact `wow-test`): `aggregateSpec`, `sagaSpec` and the specs of projections and reactors run the generated models on in-memory stores, given events, a command, then the expected events, rejection or state ([Testing](../guide/testing)). The eShop's domain modules are the reference. No module sets a coverage minimum: a merge is held to the coverage of the lines it changes.

## The contract suites

A backend implements the ports of `:spi`, and its correctness is the contract, not its own tests. The TCK holds at least one abstract spec per port: `EventLogSpec`, `SnapshotStoreSpec`, `CheckpointStoreSpec`, `LeaseStoreSpec`, `FailureLedgerSpec`, `ReservationStoreSpec`, `TimerStoreSpec`, `SinkSpec` and `TopicTransportSpec` in `:tck` (with `FailureLedgerContextsSpec`, `FailureLedgerParkingSpec` and `ReservationHoldsSpec`), and `QueryBackendSpec`, `EventQueryBackendSpec`, `DatasetQueryBackendSpec`, `AccessFilterSpec`, `DatasetAccessSpec`, `DatasetAccessSourcesSpec`, `QueryIndexManagementSpec` and `RemovedSnapshotTableSpec` in `:query-tck`. `StoreTck` runs all the store port specs against a whole store, opened through its provider as the host opens it. A backend's container test runs `StoreTck` for each store type it provides, and extends each spec it implements to supply a fresh store of its own: PostgreSQL and MongoDB run the seven store specs and the snapshot and event query specs. `:tck-containers` starts the shared containers, with pinned images. [Write a Backend](./backends) shows how.

## Documentation and scripts

- The documentation's checks run from the repository root (`pnpm check:docs-layout && pnpm check:docs-samples && pnpm check:docs-consistency && pnpm check:docs-reference && pnpm check:hygiene`): `.github/scripts/docs-layout.mjs`, `docs-samples.mjs` (which holds every sample to its source), `docs-consistency.mjs`, `docs-reference.mjs` (which holds generated reference pages and benchmark blocks to their sources) and `repo-hygiene.mjs`.
- `pnpm --filter documentation docs:build` builds the site and fails on a dead link.
- `pnpm --filter 'documentation^...' build`, then `pnpm test` in `documentation/`, builds the site and Storybook and runs the site's tests (`test/*.test.mjs`), which compile the TypeScript samples, among others.
- `pnpm test:ci-scripts` tests the CI scripts themselves, and what they hold of the workflows, the labels and the release configuration; it runs on every pull request, as the `ci-scripts` job of `ci.yml`.
- `pnpm docs:reference` regenerates the reference pages that come from the code, and a change to configuration metadata, error codes or annotations commits its output.

## The CI gates

`ci.yml` runs on every pull request, scoped by the paths it changes: a documentation-only or TypeScript-only change skips the JVM jobs.

- **JVM:** `:check` in seven shards (`host`, `apps`, `runtime`, `gradle-plugin`, `compiler`, `manifest-tools` and `rest`, the last with the publication check), and `:integrationTest` in five shards.
- **TypeScript:** static checks, the unit matrix, the package checks, the Storybook interactions, the eShop web app and the consoles.
- **Documentation:** the site, its layout and repository hygiene.
- **Coverage:** the `patch-coverage` job requires at least 80% of the changed main-source lines executed (`.github/scripts/patch-coverage.mjs`, Codecov's 80% target with 0% threshold; partially branched executed lines count as covered), judged from the run's own reports; the asynchronous `coverage` job uploads to Codecov, whose statuses are informational. The nightly run on `main` fails on a drop of more than 0.5 point overall or 1 point on a flag (`coverage-trend.mjs`), and when no nightly of a week earlier has a complete report to compare with. A total Codecov does not answer (a 5xx, a 429 or no answer) after three tries, or, for the night's own report, by the end of its 20-minute wait (and then the night's overall total with it), is named and left out, and the other totals are judged; when no total could be compared and one of them went unanswered, the run fails.

`ci-gate` is the merge signal, which branch protection requires with PR Safety: it passes when every gating job that ran passed, and, on a pull request with coverage, when the `patch-coverage` job's patch verdict does not fail (the informational `coverage` and `coverage-trend` jobs sit outside `ci-gate`). On pull request and push CI runs, a failed test runs again up to twice to show whether it is flaky, and a test that passes only on a retry still fails the build: a flaky test is fixed, not tolerated. Nightly and manually dispatched runs (`workflow_dispatch`, including `mongo-cluster.yml`) disable Gradle test retries so races fail on the first attempt; any Gradle run can also opt out with `-Pwow.test.retry=false` or `WOW_TEST_NO_RETRY=true`.
