# eShop DX gaps

This file lists the developer-experience gaps the eShop runs into (decision D159). The eShop is written as a Wow user would write it. That user reads only the public documentation (wow.ahoo.me, the `README`s) and the Skills (`skills/`). They do not read Wow's sources, design records or tests. Anything that user would find unclear, missing or awkward goes here. The gaps marked as blocking M7 must be closed before M7 starts (roadmap, M6e). This file is a ledger: delete an entry once its gap is closed.

## Format

Each entry gets a heading `### G<n>. <short title>`, followed by these fields:

- **Work package**: the work package that ran into the gap (E.0 to E.6).
- **Area**: build, compiler, kernel, host, edge, backends, testing, docs or Skills.
- **What happened**: what the user tried, and what they saw or could not find.
- **Where they looked**: the public pages and Skills they read.
- **Workaround**: what the eShop does instead, if anything.
- **Proposed fix**: what would close the gap. This can be documentation, an API change or a default.
- **Blocks M7**: `yes` or `no`, and why.

## Entries

### G8. D144 calls the inventory's handler a reactor, but only a saga can send a command

- **Work package**: 6.3e
- **Area**: docs
- **What happened**: The decision describes the inventory's handler as a reactor on the order stream that sends `CommitReservation`. In V10 a `@Reactor` handler returns nothing. Only a `@Saga` derives commands, through `SagaContext.command`.
- **Where they looked**: decisions D144 and D67; the KDoc of `@Reactor` and `@Saga`.
- **Workaround**: `OrderStockSaga` is a `@Saga`.
- **Proposed fix**: Word the decision and the guide as "a saga". State plainly in the programming model page that sending a command makes the processor a saga.
- **Blocks M7**: no.
- **Met again**: in E.5. The guide now says it ("A reactor cannot send a command"), but the roadmap still calls the payment "a reactor over a simulated payment gateway". The gateway's answer becomes a command on the payment, so `PaymentGatewaySaga` is a saga that does the outside call itself.

### G13. Tenants across services match only by convention

- **Work package**: 6.3e
- **Area**: host, docs
- **What happened**: The shop's saga addresses the inventory's stock as `stock.ref(order's tenant, productId)`. It works because both services serve anonymous callers in the default tenant `(0)`. Nothing documents that a cross-context reference carries the sender's tenant into the target, or what happens when the target has a fixed tenant policy for the aggregate.
- **Where they looked**: the host's `wow.aggregates.*.tenant` keys; decision D116.
- **Workaround**: Both services run with the default tenant.
- **Proposed fix**: Document how a tenant crosses contexts. Have the target's admission check a cross-context command's tenant against its tenant policy, with a clear rejection.
- **Blocks M7**: no, but it needs settling before multi-tenant users go cross-context.
