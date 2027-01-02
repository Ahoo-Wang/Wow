# Contributing to Wow

How a change gets in. Who decides what, how to build and test, and which design page to read first are in [AGENTS.md](AGENTS.md). What a change is held to is in the [constitution](documentation/designs/constitution.md), the [principles](documentation/designs/principles.md) and the design page of the directory it touches; those win over this file.

First search the [issues](https://github.com/Ahoo-Wang/Wow/issues) and pull requests, and go on with one that covers yours. New here? Open an issue from its template; what AGENTS.md leaves to the owner is agreed there before the pull request. A 9.x fix goes to the `v9` branch. A vulnerability is never a public issue: see [SECURITY.md](SECURITY.md). The [Code of Conduct](CODE_OF_CONDUCT.md) applies.

## Before a push

The commands are in AGENTS.md. CI runs all of them again, with the modules that depend on yours, so run here only what answers sooner:

- every touched module's `check` and `:architecture:test`; for a TypeScript package its lint, type check, tests and API report;
- the `integrationTest` of a module whose store, broker or start-up you changed;
- `pnpm docs:reference` and the documentation checks, when you touched a page, a doc comment or an API-level mark;
- last, `scripts/patch-coverage-local.mjs` with every module whose tests take the changed lines.

The git pre-push script `scripts/pre-push.sh` runs what takes seconds, the formatting and the documentation checks; its head says how to install it.

- See each new test fail without the fix, on `main` or with the behaviour broken by hand. A test that was never red proves nothing.
- A changed line that can be reached gets a test of its behaviour. One that cannot is named in the description, with why. Code is never reshaped for the number.
- Push a finished round, not each commit: a push cancels the running CI and starts it again.

## Opening a pull request

**Scope: one concern.**
- Fix a defect as a rule, not as one case. Before writing, read every place the rule must hold; fix them together, under one table of tests with a row for each, and list the places nobody had filed. Broken again after two merged fixes, a rule gets [one home](.github/RULES.md) first.
- Of the changes that make the rule hold, make the smallest. The rule is what the report shows broken. What only stands near it goes into an issue: another cause, another feature, a gap that needs machinery or a public signature of its own.
- Small enough to read whole in one sitting, or split by layer, each part right on its own.
- A pull request merges when what it changes is right and nothing is worse than on `main`: what worked before still works.
- `severity: low` defects, and medium ones of wording or display only, may share a pull request per module: a commit each, at most about ten fixes or 300 lines outside tests.
- A defect found while moving code gets a pull request of its own: inside a move nobody would see it.

**Title.** A conventional commit, with `!` when it breaks: `fix(kernel): handle an empty event stream`. It becomes the commit on `main`, and its type picks the release-notes label (`title-label.mjs`).

**Labels.** Add one `compat:` label by hand, the highest that holds; a breaking level goes with `breaking-change`. `pr-labeler.yml` adds `breaking-change` itself, from the title, the body, or a line taken out of an ABI dump, an API report, a surface list or the frozen routes, or a configuration key that is gone. When that breaks nobody, a maintainer removes the label after the last push and says why. `allow-large-removal` is given by hand, after review.

**Body.** Fill in the template, so that a reader can check it without asking:
- the goal; which behaviour changes and which does not; what was run and what it answered;
- `Fixes #N` for each issue this fixes, and for no other: GitHub closes any issue named after "closes", "fixes" or "resolves", whatever the sentence says. For the rest write "see #N";
- whether the structure of REST or of stored data changes, and where the owner agreed to it;
- what a new refusal would stop in real services, in numbers;
- for each named duration or default of a Promised or Experimental key that changes, `Limit: <name> <old> -> <new>; guards <against what>; Owner: <link>`, or in place of the last two `guards nothing, <why>` or `tightens, <why>`, which the reader confirms; for a Tuning key whose default changes, `Default: <key> <old> -> <new>; <effect>` (no owner's word needed); for each new key, `Key: <key>; #<issue with its gain>`. PR Safety names what is missing;
- `## Breaking`: who is affected, which signatures or formats changed and what to do, or `None.`, with why when a line of the public surface goes. What is visible but breaks nobody goes under `## Behaviour changes`.

**Runs that CI does not make on a pull request.** Start them on your branch, link them in the body, and read the result before merging: auto-merge does not wait for them.
- MongoDB collections, indexes or shard keys: `mongo-cluster.yml`. Otherwise only the nightly meets a sharded cluster.
- A hot path (decide, append, a subscription's work per entry), or a new minor version of a driver under one: `bench.yml` against `main`, on the tier that runs the code ([how](test/benchmarks/README.md)).

**Merging.** Open it ready, not as a draft: a draft costs the same CI and cannot auto-merge. `gh pr merge <n> --squash --auto --match-head-commit <sha>` merges the head that was reviewed. Turn auto-merge off before pushing again: a push leaves it on, and PR Safety does not see that a test changed after the review. Merging `main` in needs no new review when it touches none of your files. Never push to a Renovate pull request, which stops rebasing after someone else's commit: what the update needs is a pull request of its own.

## Who reviews

| Level | Change | Review |
|---|---|---|
| deep | more than 300 lines of published main code; a workflow that publishes or holds a secret | a session or person that did not write it does what a quick one asks and reads every line, each failure path and each order of steps |
| quick | 101 to 300 lines; at any size, what cannot be taken back or goes wrong unseen; other CI, build and deployment changes; a ruler: limits, coverage exclusions, exceptions, check scripts, the constitution, the principles | one that did not write it reads the diff, searches the repository for the same pattern and answers four questions: is the rule right; which place was missed and what can go; would the tests turn red; what does it loosen, delay, cache or bound, which assertion that stood before does it change (PR Safety lists them), what mechanism, key or public name does it add, and where is the owner's word, or the issue with its measure? No answer, or a finding of medium or above, makes it a deep one |
| none | the rest | its author; the patrol samples |

- *Cannot be taken back*: stored structures, message formats, REST; from 10.0.0 on also the SPI, the published API and configuration keys.
- *Goes wrong unseen*: access and masking; queries, statistics and the analytics catalog; concurrency, retries, leases and cancellation.

*Severity*, of a finding as of an issue:

- `critical`: data lost or corrupted, a secret shown or a tenant boundary crossed, on a default path;
- `high`: the same on another path a real deployment takes, a wrong answer, or a valid build, start or upgrade refused;
- `medium`: wrong on an edge path, or a contract or a screen that misleads;
- `low`: the rest, such as texts, diagnostics or a test's own defect.

The body carries `Review: deep <commit> <findings of medium or above> <link>`, `Review: quick …` or `Review: none <why>`. PR Safety computes the level from lines and paths and refuses a lower one. Raise it yourself when you know what a path does not show; only a pure move, rename or comment may lower it: `Review: none only a move`, `only a rename` or `only comments`. The patrol reads each. Dependency bots are exempt for lines that only change a version, a digest or a commit pin.

- The reader gets the rule and the commit, never the author's conclusions or list of places. A session you start yourself counts.
- Post the report on the pull request or in its body, with what was read and found sound, and a line for each finding: fixed, with a test that was red before; not a defect, and why; or outside this change, with its issue. The line of a deep review, or one that counts a finding, ends with the link to it, or "below".
- `<commit>` is the one that was read. When later commits do more than fix its findings, have it read again. When they do not, the body says so, `Since: <head> <what they do>`. PR Safety asks for it when main code, a workflow or a build changed since the read commit; that tests and pages did is for the author to see.
- A security finding goes into a private advisory. Its fix is an ordinary pull request that states the rule it restores and never the hole.

## What a review holds a change to

Checks already hold module boundaries, compatibility code and internal types on public signatures (`:architecture`), ABI dumps (`checkKotlinAbi`), code size (`detekt` and ESLint), and licence headers (`repo-hygiene.mjs`). A review spends its time on what no check sees, and verifies what the body claims: it compares the lines, reads the dump ([how](documentation/designs/06-modules.md#7-接口清单)), opens the run.

- **One source.** Does this rule already live somewhere? Call it, or say why it must be written twice and hold both to one conformance test. Code that looks alike but would change for different reasons stays apart.
- **The right place.** New code and a fix alike go into the layer and the class that own the matter, not to the call site. No branch by backend or type where a port can carry the difference. What an object can do is asked of the object, through a member that answers "cannot" by default, not guessed from its class or its wiring. A default on a `@WowSpi` port that answers as if the thing were done is a defect: a wrapper that forgets to pass the call on loses it without a word (#9787, #8560). Look at every wrapper of the port. Masking and access are decided once, where data crosses the boundary, not again in each caller.
- **Nothing extra.** Of two correct changes, the smaller. No dead code, no option nobody reaches, no overload that only supplies a default. What a framework or a database guarantees is not checked, converted or tested again without a requirement or a reproduced failure.
- **A small surface.** `internal`, or `@InternalWowApi` when only Wow's own modules need it: what has no mark is frozen from 10.0.0 on. A type keeps its collections private and answers the question its callers ask. More than three tuning parameters become one validated `XxxOptions`.
- **Failure paths.** Cancellation, timeout, retry and a crash between any two steps each have a defined, tested answer. Once part of a call may have been written, it answers for every part and does not throw. State is settled before the caller is answered. What a bounded wait stopped waiting for is refused or finished, never reported as done. A limit that cannot be met fails visibly: falling back to a second mechanism could commit one request twice (#6535).
- **Cost.** No extra round trip, allocation or lock in deciding, appending or handling an entry, and no blocked thread. A lock is per partition, never global.
- **Tests.** They assert behaviour, not implementation, at the narrowest layer that shows it, and wait for an event, not for time. A test that something does *not* happen is shown to fail with the guard taken out.
- **Words.** An error says what to do. Comments and KDoc are in English and short, say why and not what, state contracts, limits and failures, and are still true after the change; no code is commented out. What a change takes along is in AGENTS.md; a page changes in English and in Chinese.

## Moving code

Checks hold main code to 600 code lines, and what is over them only shrinks:

- Detekt `LargeClass` refuses a larger Kotlin class (comments, blank lines and imports aside). `:architecture:test` requires a `// LargeClass: one-lock|one-grammar|one-table — <reason>` comment beside each `@Suppress("LargeClass")` in main code.
- ESLint `max-lines` refuses a larger TypeScript or workspace script file. `pnpm test:ci-scripts`, once `pnpm install` ran, holds each higher ceiling in an `eslint.config.js` to what its file has.
- `:architecture:check` freezes the cyclic package edges of `core/runtime`, its dependencies onto `me.ahoo.wow.runtime.node..`, and its constructors that accept a borrowed `Object` monitor or the concrete owner (`this`) that calls them.

Never split one monitor across files by passing a lock or a concrete owner into a helper slice. When a file has to be split:

- The pull request only moves. Compare the removed lines with the added ones, ignoring whitespace, and list in the body every line that is not a move.
- Move a responsibility with one reason to change, together with the lock that guards its state. When that would open most of its owner's private state, or cut through decisions made under one lock, leave it whole and say why.
- A rename is a commit of its own, first. Test names, assertions and timeouts stay as they were.

## When CI fails

- Your change broke it: fix that before anything else.
- A test that fails once is a defect until its cause is known, however unrelated it looks. File it the same day as `Failing test: <class or file> > <test>`, in the log's words and labelled `failing-test`, unless it has an issue: then link the failed job there. The sweep of `nightly-issues.yml` files what was red on `main` or passed only on a re-run, but by day not what `main` has passed since, so do not wait for it. Find the interleaving by reading the code. Then re-run the failed job once, so that the pull request can merge. Do not raise a timeout: behind one was an entry the runtime had lost (#5743). A Gradle test that passes only on a retry fails the build anyway.
- The regression test holds the interleaving with a gate, not a sleep, and is red on `main`.
- The runner or the network failed: re-run the failed job of the *current* head and push nothing. Re-running an older head's run cancels the current one.
- Nobody merges past a required check without the owner's word.

## Records and issues

- Issues and milestones on GitHub are the only tracker. Each finding or postponed item is one issue, with its type, `area:` and `severity:` labels from the start (a script's, when it is taken up). A milestone is a release's scope; an open issue without one is backlog.
- Before you start on an issue, see whether somebody has, then say on it that you do: `Taken: <which part>, <day>`. Push the branch early, and say so when you give up. Two sessions once wrote the same first pull request of #10399.
- A change that takes several pull requests starts as an issue of about a screen: the goal, the invariants with the test that holds each, the order, what will be measured. Detail that needs a line-by-line review goes into its design page with the first code that uses it; before there is code, into a comment there.
- A defect in a first-party dependency (CoSec, CoSky and the like) is filed in its own repository, and the two issues name each other.
- Report what you saw: a pushed commit from `git ls-remote`, a pull request number or a test count from the output. When a figure you reported proves wrong, correct it where you reported it and look again at what was decided on it.
- A rule or a Skill that is wrong, missing or useless is changed with proof, or raised as an issue `Rule: <file or kind>`. A new, changed or deleted one says in its pull request how it will show that this was right. Before you change one, or a check or a limit, read [how the rules correct themselves](.github/RULES.md).
