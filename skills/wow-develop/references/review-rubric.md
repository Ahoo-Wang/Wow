# Review rubric

Judge behavior before style. Each finding: file and line, what goes wrong, when it triggers, and the smallest correct direction. Verify each item against the target's source; the rubric says what to look for, not what is true.

## Model

- A decide function that mutates the state, reads a clock or a random source directly, or does blocking I/O without `@Blocking`; an act undone in `onAppendFailure` not keyed by `attemptKey()` (reusing the command's request id replays the undone call on retry).
- An evolve function with services, I/O, a clock, or a missing `onSourcing` for an event the aggregate produces.
- A command function returning `Decision` where its return type could name its events (one event kind: return it, or `E?`), or without `@OnCommand(produces)`.
- A business rule failed by an exception other than `reject(code, …)` / `RejectedException` or a domain-originated `require` (`check` / `IllegalStateException` fails the command with 500); an error code without `@ErrorCode`, with the `wow.` prefix, or reused.
- A check of the command's own shape in decide (a quantity not positive, a blank name, an empty list) with an error code, instead of a Jakarta constraint on the command class; a constraint inside a single nested object without `@field:Valid` on its property, or inside a collection's elements without `List<@Valid OrderItem>` and `-Xemit-jvm-type-annotations` on that Kotlin module (`@field:Valid` on the collection logs `HV000271`); a service with constraints but no Bean Validation provider (they are then never checked).
- A tenant or owner in a command body; an aggregate id field the route also carries (`@AggregateId` when the body is meant to name the aggregate, else `command.ref.id`); a `CommandTransformer` that only copies an id out of the body (`@AggregateId` does it); the caller's identity read from a raw header instead of the `Caller`.
- A unique key that does not include the tenant without meaning to be global; one key that several aggregate types share, reserved in each of them; uniqueness checked by a query instead of `DecideScope.reserve`.
- An event changed after release without `@Revision` and an `@Upgrade` chain (a field removed or renamed whole at the same revision needs at least its name in the class's `@JsonIgnoreProperties`, or `@JsonAlias` on its one successor), a typed `@JsonAnySetter` entry on an event or decided command (only `JsonNode`/`TreeNode` or nullable `Any?`), a scheduled command's field dropped without either, an event deleted instead of retired, or the Manifest baseline updated to hide a break.
- A state, an event or a command holding `@JsonUnwrapped`, an any-getter, an any-setter, `@JsonAppend`, an `Optional` or an `AtomicReference` (a nested object, a `Map` property, `T?`), or `schemaOverrides` declared only to let one through; a `@JsonInclude(CUSTOM)` filter that leaves out a value other than the property's default, hidden by an `equals` that passes over a member.
- A state property without an initial value; a `*State` field added or changed (altering `state.fingerprint`, including additive nullable/default fields) without bumping `@AggregateRoot(stateRevision)` and refreshing the Manifest baseline — verify either `stateRevision` is raised so untouched snapshots rebuild upfront (see `model.md`) or persistent `Wow-Freshness: behind` on untouched snapshots is explicitly accepted (renames, types narrowed from `null`, and new non-null/computed fields always require raising `stateRevision`); personal data in events.

## Processes

- A reactor that sends commands; a projection that derives commands; a saga that calls the outside world.
- A saga whose expected rejections have no `@OnRejected` (the aggregate parks); a command id that is not deterministic.
- A projection without a version guard; a reactor without the invocation key on its outside call.
- A handler that filters `event.events` by type instead of a typed handler.
- A new reactor or saga over existing history whose start position would act on the past; a cross-context subscription that must not miss history but starts at the end.
- Retries added to hide a failure the code should classify (`@Retry(unrecoverable)`).

## Across contexts and hosting

- A cross-context saga on a node without Kafka, a target without `command-intake`, a command topic with a partition count other than `wow.log.partitions`, or a peer's api module missing from the class path.
- A synchronous call where a command and receipt would do, or one without `@Sends(calls)`.
- `wow.log.partitions` changed after the log was created; a context name with a dot or upper case; `.allow-other-tenants: true` used to bypass a fixed-tenant startup refusal.
- Application code calling `CallerResolver.resolve` directly instead of `PublicCallers`; checking the removed `Wow-Rebuilding` header instead of `Wow-Freshness` (`current`, `rebuilding`, `behind`, `unknown`).
- The internal port reachable from outside the platform's network (it carries no authentication).
- A V10 module depending on a 9.x module, or a 9.x annotation in a V10 module.

## Tests

- A behavior change without a spec, or a spec that asserts nothing a regression would break (`expectNoError` alone).
- A JUnit function that returns a value (skipped silently).
- A saga test without `expectDeterministic()` where determinism matters; a rejection path untested.
- A command constraint tested in a spec (`aggregateSpec` runs no admission) instead of at the server, by the 400 `wow.command.invalid` and its violation's path and constraint.
