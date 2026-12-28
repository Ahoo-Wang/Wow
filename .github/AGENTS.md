# Workflows, CI scripts and runners

For whoever changes `.github`, `scripts`, `codecov.yml` or `renovate.json`. What only one workflow or script does is in the comment at its head: read it before you change the file, and keep it true. Releasing is in [RELEASING.md](../RELEASING.md); reviews, and what to do when CI is red, in [CONTRIBUTING.md](../CONTRIBUTING.md); what a new check owes, and one that is loosened or deleted, in [RULES.md](RULES.md). A new action, secret, manually dispatched workflow or repository setting, and any change of the machines in `gcp-ci` but Renovate's, needs the [owner](../AGENTS.md#ask-the-owner-first) first.

## What decides a merge

Two required checks on `main`, and nothing else:

- **`ci-gate`**, the last job of `ci.yml`: every gating job passed or was left out by the scope, and `patch-coverage` holds. A new job goes into its `needs`, or its failure stops nobody (`release-admission.test.mjs` allows only the informational `coverage` and `coverage-trend` jobs outside it).
- **PR Safety** (`pr-safety.sh`): no mass deletion, and no dependency update that deletes files; in `pr-rules.mjs`, the review line, that what it names is the code that merges, the size of the rule files and design pages, and no edit, rename or removal under `frozen/<x.Y.0>/` once the base is `x.Y.0` or later; in `pr-guards.mjs`, what the body says of a duration, a default or a key it changes and of a break. It has no concurrency group, because a cancelled run of a required check blocks the pull request.

Codecov (`coverage` and `coverage-trend`), the dependency graph and the stories in Firefox and WebKit only inform.

## What runs when

| Event | What runs |
| --- | --- |
| A pull request into `main` or `release-x.y`, or a push to one | `ci.yml`: the jobs the changed paths need, on JDK 25 and Node 24. In a pull request the next push cancels it; on a branch it finishes, so that its jobs save their caches, and only the newest push waits |
| `ci.yml` dispatched, by the nightly, a release or by hand | Every job, and also JDK 21 and Node 22, the lowest versions Wow supports, which would cost every pull request too many runners. Nothing cancels it |
| A night after `main` moved | `nightly.yml` dispatches `soak.yml`, `mongo-cluster.yml`, `ga-e2e.yml`, `typescript-storybook-browsers.yml` and a full `ci.yml` |
| Every Saturday night | `nightly.yml` dispatches `migration-rehearsal.yml` |
| By hand | `bench.yml`, and any of the above: `gh workflow run <file> --ref <branch>`, once the file is on `main` |
| A release | `package-deploy.yml`. It alone calls `image-deploy.yml` and `chart-deploy.yml`, so that a release is admitted once |

- `gh workflow run ci.yml --ref <branch> -f update-screenshots=true` takes new Storybook baselines. It compares none, so neither a release nor the nightly counts it; nor one of `soak.yml`, `ga-e2e.yml` or `migration-rehearsal.yml` with other inputs than the defaults, which its `run-name` tells (`ci-run.mjs`).
- `nightly-issues.yml` keeps one issue a workflow and one a failing test: it opens on red, collects what follows, and closes on green only when a comment names a cause or a pull request (`Cause: …`). A run that is missing counts as red. It sweeps on a schedule, because GitHub sends no event for a run that a workflow dispatched. A new nightly workflow has no schedule of its own and goes into `nightly.yml` and `nightly-issues.mjs` (`nightly-issues.test.mjs`).

## Which jobs a change runs

`ci-scope.mjs` decides from the changed paths.

- A path it does not know runs everything, but not under a top directory it knows: a new app, package or Gradle build there gets its job and its paths by hand (`ci-scope-invariants.test.mjs`). A rule that is too narrow shows only at night, on `main`.
- A test that reads a file outside its module needs that path in the scope, or the file can change without the test. `ci-scope.test.mjs` finds the TypeScript tests that do this; for a Kotlin test, add the path yourself.
- A pull request is scoped by its base commit's rules and its own together, so that it cannot turn its own checks off; a rule it narrows takes effect after the merge. The base's copy also reads the pull request's `settings.gradle.kts`, `build.gradle.kts` and `ci.yml`. To write these in another form, or to remove a package the script names, merge a script that reads both first.
- The scripts of PR Safety and of the labeler run from the base commit as well: a change to them works only once it is on `main`.
- Each module is in one check shard and each container suite in one integration shard, balanced by measured time (`integration-shards.mjs`).

## Secrets, caches and pinned inputs

Workflows run code that others wrote: a pull request's, an action's, a package's. These rules keep it away from what can publish. A test lists its exceptions, each with a reason; adding one loosens the check.

| Rule | Held by |
| --- | --- |
| A job that can run on `pull_request` holds no secret and can write nothing | `pull-request-tokens.test.mjs` |
| A job that holds a secret or can write restores no cache, nor does one whose files it publishes | `workflow-caches.test.mjs` |
| What no lockfile pins runs as the last step, in the container of `run-unpinned.sh` | `unpinned-installs.test.mjs` |
| A release job takes an artifact by the ID of its upload, never by name | `package-deploy.test.mjs` |
| An image is named by tag and digest, a downloaded tool by its SHA-256, and Renovate moves both | `workflow-images.test.mjs` |
| An action has the same commit in every workflow | `repo-hygiene.mjs` |

What no check sees everywhere:

- An action is pinned to a commit SHA, with its version in a comment beside it; only the release workflows and `pr-labeler.yml` are tested for it.
- `pull_request_target` runs with a token that can write. Never check out or run the pull request's code there; its title and body reach a script only through `env`.
- When an action in `CACHE_INPUTS` (`workflow-caches.test.mjs`) gets a new major version, read its inputs again: the test knows only the caches it was told of.
- Only `main` writes the Gradle cache of GitHub Actions; every other run reads it.
- Hold a dependency at an old version only for a regression of its own, never to keep a generated page as it was.

## Runners

Every job must pass on GitHub's own runners. The machines on Google Cloud only make it faster: repository variables turn them on, and without those CI runs as before. How they are built and run is in [gcp-ci/README.md](gcp-ci/README.md).

- **A fork's pull request never runs on them**, since anyone can open one. A job of `ci.yml` takes its runner from the outputs of the `scope` job, never from the variable; the dispatcher and the machine check again (`gcp-ci.test.mjs`).
- Only `gcp-cache-warm.yml` writes the shared Gradle build cache, on `main` and without a secret. Workflows that publish or deploy never get its address.

## Coverage

- `patch-coverage.mjs` judges the changed lines of main code from the run's own reports: at least 89% covered. A changed file in no report is a warning; no report of its kind at all is a failure.
- `coverage-trend.mjs` compares each night with the one a week before. The reports come from `coverageReport` and `integrationCoverageReport` in `test/code-coverage-report`.
- A flag in `codecov.yml` gets no `paths`: it would widen every component to the whole flag. A file is excluded there only when the tool cannot see its code, with the reason and the test that covers it.

## Changing a script or a workflow

- Run `pnpm test:ci-scripts` after any change here: it takes about a minute and needs no install. CI runs it on every pull request, whatever its scope.
- A script imports only Node's own modules and its neighbours. `repo-hygiene.mjs` refuses one that nothing calls, and a workflow trigger that names a branch we do not have.
- Before you change how a release publishes, read the workflow and the publishing part of `build.gradle.kts` together: one uploads what the other builds. No pull request can run a release, so three jobs of `ci.yml` stand in for it, on the same inputs: `Check (rest)` for Maven, `Package` for npm, `Image platforms` for the images.
