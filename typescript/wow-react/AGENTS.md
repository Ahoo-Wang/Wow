# `@ahoo-wang/wow-react`

React hooks for Wow queries. Workspace, public surface and flaky tests are in [typescript/AGENTS.md](../AGENTS.md).

- **What a query hook does is the table in section 3 of [the design](docs/design/architecture.md)**: status, result, error and the running request after each event. Change a cell only on purpose, and say in the pull request which one.
- A query hook runs a client method that it is handed as `execute`; `useDatasets` and `useQueryDescriptor` are handed a client. None builds a route, a request or a client, and none defines a query type of its own: both belong to `@ahoo-wang/wow-client`.
- The query hooks share one state machine, `src/internal/useQueryRunner.ts`. `useDatasets` and `useQueryDescriptor` have a second, `src/internal/useTaggedResource.ts`: look there too when you mend one. Both are this package's own, so that no change in `@ahoo-wang/fetcher-react` can change what Wow promises.
- Tests do not mock what a hook stands on. They use a real `Fetcher` and query client over `test/support/fakeServer.ts`, because races, aborts and StrictMode are what goes wrong here.
