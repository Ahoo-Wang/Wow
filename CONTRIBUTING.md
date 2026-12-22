# Contributing to Wow

How a change gets in, and how these rules correct themselves. Who decides what, how to build and test, and which design page to read first are in [AGENTS.md](AGENTS.md). What a change is held to is in the [constitution](documentation/designs/constitution.md), the [principles](documentation/designs/principles.md) and the design page of the directory it touches; those win over this file.

New here? Search the [issues](https://github.com/Ahoo-Wang/Wow/issues) and open one from its template; what AGENTS.md leaves to the owner is agreed there before the pull request. A 9.x fix goes to the `v9` branch. A vulnerability is never a public issue: see [SECURITY.md](SECURITY.md). The [Code of Conduct](CODE_OF_CONDUCT.md) applies.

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
- Fix a defect as a rule, not as one case. Before writing, read every place the rule must hold; fix them together, under one table of tests with a row for each, and list the places nobody had filed.
- A place found after the review began goes into an issue. A pull request merges when what it changes is right and nothing is worse than on `main`.
- `severity: low` defects, and medium ones of wording or display only, may share a pull request per module: a commit each, at most about ten fixes or 300 lines outside tests.
- A defect found while moving code gets a pull request of its own: inside a move nobody would see it.

**Title.** A conventional commit, with `!` when it breaks: `fix(kernel): handle an empty event stream`. It becomes the commit on `main`, and its type picks the release-notes label (`title-label.mjs`).

**Labels.** Add one `compat:` label by hand, the highest that holds; a breaking level goes with `breaking-change`. `pr-labeler.yml` adds `breaking-change` itself, from the title, the body, or a line taken out of an ABI dump, an API report or a surface list. When such a line breaks nobody, a maintainer removes the label after the last push and says why. `allow-large-removal` is given by hand, after review. Each label's description on GitHub says when it applies.

**Body.** Fill in the template, so that a reader can check it without asking:
- the goal; which behaviour changes and which does not; what was run and what it answered;
- `Fixes #N` for each issue this fixes, and for no other: GitHub closes any issue named after "closes", "fixes" or "resolves", whatever the sentence says. For the rest write "see #N";
- whether the structure of REST or of stored data changes, and where the owner agreed to it;
- what a new refusal would stop in real services, in numbers;
- `## Breaking`: who is affected, which signatures or formats changed and what to do, or `None.`. What is visible but breaks nobody goes under `## Behaviour changes`;
- the review line (next section).

**Runs that CI does not make on a pull request.** Start them on your branch, link them in the body, and read the result before merging: auto-merge does not wait for them.
- MongoDB collections, indexes or shard keys: `mongo-cluster.yml`. Otherwise only the nightly meets a sharded cluster.
- A hot path (decide, append, a subscription's work per entry), or a new minor version of a driver under one: `bench.yml` against `main`, on the tier that runs the code ([how](test/benchmarks/README.md)).

**Merging.** Open it ready, not as a draft: a draft costs the same CI and cannot auto-merge. `gh pr merge <n> --squash --auto --match-head-commit <sha>` merges the head that was reviewed. Turn auto-merge off before pushing again: a push leaves it on, and the new head would merge unread. Merging `main` in needs no new review when it touches none of your files. Never push to a Renovate pull request, which stops rebasing after someone else's commit: what the update needs is a pull request of its own.

## Who reviews

| Level | Change | Review |
|---|---|---|
| deep | more than 300 lines of published main code; a workflow that publishes or holds a secret | a session or person that did not write it does what a quick one asks and reads every line, each failure path and each order of steps |
| quick | 101 to 300 lines; at any size, what cannot be taken back or goes wrong unseen; other CI, build and deployment changes; a ruler: limits, coverage exclusions, exceptions, check scripts, the constitution | one that did not write it reads the diff, searches the repository for the same pattern and answers three questions: is the rule right, which place was missed, would the tests turn red? No answer, or a finding of medium or above, makes it a deep one |
| none | the rest | its author; the patrol samples |

- *Cannot be taken back*: stored structures, message formats, REST; from 10.0.0 on also the SPI, the published API and configuration keys.
- *Goes wrong unseen*: access and masking; queries, statistics and the analytics catalog; concurrency, retries, leases and cancellation.

The body carries `Review: deep <commit> <findings of medium or above>`, `Review: quick …` or `Review: none <why>`. PR Safety computes the level from lines and paths and refuses a lower one. Raise it yourself when you know what a path does not show; only a pure move, rename or comment may lower it: `Review: none only a move`, `only a rename` or `only comments`. The patrol reads each. Dependency bots are exempt.

- The reader gets the rule and the commit, never the author's conclusions or list of places. A session you start yourself counts.
- Post the report on the pull request, linked in the review line when it has findings, with a line for each: fixed, with a test that was red before; not a defect, and why; or outside this change, with its issue.
- `<commit>` is the one that was read. When later commits do more than fix its findings, have it read again.
- A security finding goes into a private advisory. Its fix is an ordinary pull request that states the rule it restores and never the hole.

## What a review holds a change to

Checks already hold module boundaries, compatibility code and internal types on public signatures (`:architecture`), ABI dumps (`checkKotlinAbi`), and file size and licence headers (`repo-hygiene.mjs`). A review spends its time on what no check sees, and verifies what the body claims: it compares the lines, reads the dump, opens the run.

- **One source.** Does this rule already live somewhere? Call it, or say why it must be written twice and hold both to one conformance test. Code that looks alike but would change for different reasons stays apart.
- **The right place.** The cause is fixed in the layer that owns it, not at the call site. No branch by backend or type where a port can carry the difference. What an object can do is asked of the object, through a member that answers "cannot" by default, not guessed from its class or its wiring. A default on a `@WowSpi` port that answers as if the thing were done is a defect: a wrapper that forgets to pass the call on loses it without a word (#9787, #8560). Look at every wrapper of the port. Masking and access are decided once, where data crosses the boundary, not again in each caller.
- **Nothing extra.** No dead code, no option nobody reaches, no overload that only supplies a default.
- **A small surface.** `internal` unless another module needs it. A type keeps its collections private and answers the question its callers ask. More than three tuning parameters become one validated `XxxOptions`.
- **Failure paths.** Cancellation, timeout, retry and a crash between any two steps each have a defined, tested answer. Once part of a call may have been written, it answers for every part and does not throw. State is settled before the caller is answered. What a bounded wait stopped waiting for is refused or finished, never reported as done. A limit that cannot be met fails visibly: falling back to a second mechanism could commit one request twice (#6535).
- **Cost.** No extra round trip, allocation or lock in deciding, appending or handling an entry, and no blocked thread. A lock is per partition, never global.
- **Tests.** They assert behaviour, not implementation, and wait for an event, not for time. A test that something does *not* happen is shown to fail with the guard taken out.
- **Words.** An error says what to do. Comments and KDoc are in English, say why, state contracts, limits and failures, and are still true after the change; no code is commented out. What a change takes along is in AGENTS.md; a page changes in English and in Chinese.
- **Size.** Small enough to read whole, or split.

## Moving code

`repo-hygiene.mjs` refuses a new main source over 600 lines and lets no older one grow. When a file has to be split:

- The pull request only moves. Compare the removed lines with the added ones, ignoring whitespace, and list in the body every line that is not a move.
- Move a responsibility with one reason to change, together with the lock that guards its state. When that would open most of its owner's private state, or cut through decisions made under one lock, leave it whole and say why.
- A rename is a commit of its own, first. Test names, assertions and timeouts stay as they were.

## When CI fails

- Your change broke it: fix that before anything else.
- A test that fails once is a defect until its cause is known, however unrelated it looks. File it the same day as `Failing test: <class or file> > <test>`, in the log's words and labelled `nightly-failure`, unless the nightly run already has, and find the interleaving by reading the code. Then re-run the failed job once, so that the pull request can merge. Do not pass over it as unrelated, and do not raise a timeout: behind one timeout was an entry the runtime had lost (#5743). A Gradle test that passes only on a retry fails the build anyway.
- The regression test holds the interleaving with a gate, not a sleep, and is red on `main`.
- The runner or the network failed: re-run the failed job of the *current* head and push nothing. Re-running an older head's run cancels the current one.

## Records and issues

- Issues and milestones on GitHub are the only tracker. Each finding or postponed item is one issue, with its type, `area:` and `severity:` labels from the start (a script's, when it is taken up). A milestone is a release's scope; an open issue without one is backlog.
- A change that takes several pull requests starts as an issue of about a screen: the goal, the invariants with the test that holds each, the order, what will be measured. Detail that needs a line-by-line review goes into its design page with the first code that uses it; before there is code, into a comment there. Issues are public: no security holes, no real businesses.
- A defect in a first-party dependency (CoSec, CoSky and the like) is filed in its own repository, and the two issues name each other.
- Report what you saw: a pushed commit from `git ls-remote`, a pull request number or a test count from the output. When a figure you reported proves wrong, correct it where you reported it and look again at what was decided on it.

## How the rules correct themselves

A mistake made once must not come back because nobody remembered it, and a rule that is wrong, or does nothing, is changed or deleted. New kinds of mistakes are found only by reading the code through and by simulation, so silence proves nothing.

| Loop | Starts | Finds | Corrects | How its own stop is seen |
|---|---|---|---|---|
| Every pull request | opened, pushed or its body edited | CI and PR Safety | the session that wrote it | without a result of the required checks nothing merges |
| Nightly | a schedule | the nightly workflows; one that should have run and did not counts as failed; so does a test that passed only on a re-run of the same commit, or was red on `main`: one issue a test | an issue opens by itself; green closes it only when it names a cause or a pull request, and red opens it again | `main` moved and no nightly finished for two days: no `x.Y.0` |
| Patrol | 7 days and 100 merged fixes, or 28 days, after the last; a script opens its issue | the script lists; a session sorts by kind, with numbers | at most two `Rule:` issues to correct first, each closed when its check is merged or, if the rule was wrong, its change | overdue by 7 days: no `x.Y.0` and no candidate |
| A rule met at work | somebody finds one, or a Skill, wrong, missing or useless, or a kind of mistake no check holds | whoever meets it | that session, with proof; else a `Rule:` issue for the patrol; what only the owner settles, an "Ask the owner" issue, open until the answer is carried out | the patrol, when it finds none, asks the owner what had to be said twice |
| Read-through | an `x.Y.0` is due | sessions that did not write the code read the whole repository, documents too | ordinary issues | no record: no `x.Y.0` |

What an `x.Y.0` needs is in [RELEASING.md](RELEASING.md#what-a-version-must-have-passed).

**Where a check goes**, so that people and all three tools (Claude Code, Codex, Antigravity) meet it:
- what must hold: CI;
- what CI would refuse only ten-odd minutes later: the pre-push script;
- what git cannot see: each tool's own hook, all calling one script. A hook may be untrusted or not run, so it only reminds;
- a long, rare procedure: a Skill in `.agents/skills/`, linked from `.claude/skills/`. What must be done every time is not a Skill, because a Skill may go unread.

**The patrol** builds the temporary copies of the real services with `main`, where it can reach them, and answers the questions in its issue. The script writes them, with lists and a table of what came of the changes. An issue closed with a question unanswered does not count.

**A rule or a Skill stays for what it does.** One that guards against a defect is judged by putting the defect back, however rare that is. One meant to make work better says in its pull request how that will show: which column of the table moves, which way and how far, or how the same tasks came out with it and without it, judged by one who does not know which is which. When nothing shows after two patrols, it is changed once, then deleted. A number says where to look, not why.

**What counts as corrected.** A type, a default, a scan of the whole repository or a table run against every backend holds it. A sentence does not, nor a test of only the place that failed. A rule that is written down and still broken becomes a check, not a louder sentence, or is deleted with the evidence. Stored formats, isolation and permissions, contracts several backends share, and whatever a text scan can hold get their check the first time; of the rest, the patrol picks the two heaviest kinds.

**Deleting.** That a check never fired is no reason to delete it: put back the defect it guards against. If it turns red, keep it; if not, repair it. A false alarm is a defect, so a new check brings cases it must let through, taken from an existing list. Once a check holds a rule, the text goes and the check's name stays.

**Keeping the ruler honest.** Tighten freely. Loosening says why in its pull request, and the patrol reads each; what the owner alone may loosen is in AGENTS.md.

**For the owner.** What the patrol needs decided it asks in "Ask the owner" issues, at most three, linked at the top of its own.
