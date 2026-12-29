# Releasing Wow

How a version is chosen, prepared, checked, published and repaired. Maven, npm, the server images and the Helm chart go out together, under one version and one tag, `v<version>`. What concerns npm alone (who may publish, the first version of a new package, the dependency audit, a failed `npm-smoke`, taking a version back, peer ranges) is in [typescript/RELEASING.md](typescript/RELEASING.md); what to know before you change a release workflow is in [.github/AGENTS.md](.github/AGENTS.md).

**The owner says yes to every release candidate and every stable release before its tag is pushed**: what Maven Central and npm have taken cannot be taken back. An alpha or a beta needs no answer: release it, then report it. Everything up to the tag needs none either.

**†** marks a check that is not built yet: do by hand what it would do.

## Choosing the version

| Version | When | What it may hold |
| --- | --- | --- |
| `x.y.Z`, a patch | Users need a fix, and nothing merged since the last stable version breaks | Fixes and additions. No break of any kind |
| `x.Y.0`, a minor | Something merged since then breaks, or new work is ready | Also breaks of what was marked as going to change (`@WowSpi`, `@ExperimentalWowApi`, the npm entries marked experimental, and configuration keys marked `Tuning` or `Experimental`), and of compiled callers whose sources still compile |
| `X.0.0`, a major | Something people build on has to go or change its meaning | Any break; what is stored stays readable or can be carried over whole |
| `x.Y.0-rc.n`, before it `-beta.n` and `-alpha.n` | To try an `x.Y.0` out | Anything. It promises no compatibility and is not for production |

What people build on, and what each level promises, is in the [principles](documentation/designs/principles.md), article ten, and on the page [API Levels](documentation/docs/en/reference/api-levels.md). How to read an ABI dump is in [06](documentation/designs/06-modules.md).

- **What merged decides, not what was planned.** `release-admission.mjs` refuses a patch that holds a break since the last stable version: a title with `!`, a `BREAKING CHANGE:` footer, or the label `breaking-change`. It cannot tell a break a minor may hold from one that must wait for a major: whoever reviews the pull request can, and you look once more here.
- A label that is wrong comes off, with the reason in its pull request; the version is not bent around it.
- An `x.Y.0` raises the oldest supported databases and their clients, JDK, Kotlin or Spring Boot only when its makers no longer fix security problems there, and only when the notes of the minor before said so.

**Which branch.** `main` releases the latest line. When it already holds a break, or when an older line needs a patch, the patch comes from `release-x.y`, cut from the last tag of that line; fixes reach it by pull request, and `ci.yml` tests it as it tests `main`. The branch needs the protection `main` has, which is a repository setting (#8453); without it, whoever merges reads `ci-gate` first.

9.x releases from `v9`, with its own workflows; `release-plan.mjs` refuses its tags here. It takes defect fixes only and no dependency updates, and from 10.0.0 on security fixes alone, for 12 months.

## What a version must have passed

On the very commit that is released:

| | Pre-release | Patch | `x.Y.0` |
| --- | --- | --- | --- |
| A full `ci.yml` run | yes | yes | yes |
| Every package of `PUBLISHED` exists at npm ([first version](typescript/RELEASING.md#the-first-version-of-a-new-package)) | yes | yes | yes |
| `soak.yml`, `mongo-cluster.yml`, `ga-e2e.yml`, `migration-rehearsal.yml` | no | those that cover what changed | all four |
| Known violations of the principles | allowed | none that the version it repairs did not have | none but the [exceptions](documentation/designs/exceptions.md), and none of those expired |
| Open issues in its milestone, titled as the version (`10.1.0` or `10.1`) | allowed | none, if it has one | none, and it has one: closed, or moved out with the reason |
| Checks the principles want by this version | no | no | all built |
| Breaking changes | allowed | none | each named in the notes |
| Release notes | from a template, completed afterwards | written before | written before |
| Up and back between it and the previous minor | no | no | from 10.1.0 on † |
| The patrol is not overdue ([its rules](.github/RULES.md)) | for a candidate | no | yes, with the nightly and the read-through |

- **A full run** is one that was dispatched. A run after a push tests only what that push changed. The nightly's counts when it ran on this commit. Admission starts the runs that are missing on the tag and waits up to 90 minutes for all. Of `ci.yml` it wants `ci-gate` and every JVM test job (every check and integration shard on both JDKs, plus `Check (runtime-springdoc)` on JDK 25), by name.
- **The four** cover: faults and hand-over under load; MongoDB sharded and failing over; the chart behind the gateway; the import from 9.x. They count with their default inputs only. A run that leaves a case out or writes new baselines has not passed. Which of them a patch needs, admission reads from the directories it changed (`LONG_RUNS` in `release-admission.mjs`).
- **Known violations** are the open issues labelled `violates-principles`; #9899 stands for the security ones, with their number and severity only. An exception names its issue in its heading, as `#<number>`: until it ends, that issue does not count. No check can tell which violation a patch brought: compare the list by hand. What a patch leaves unfixed is named in its notes; a security problem goes to the owner alone.
- **The records** are issues closed as completed, never as "not planned": the patrol's carries the label `patrol` and answers every question it asks; the read-through's the label `read-through` and the title `Read-through: <version>`, closed when its [rounds](.github/RULES.md) are done.
- **Before a candidate**, build temporary copies of the real services with this commit, if you can reach them; otherwise write "not measured" in the pull request.
- **10.0.0**: after the last change of a stored or sent format, `main` takes only fixes, tests and documents; the two rounds that end the read-through come after it too; and the release differs from the last candidate in its version number alone. It has no minor to go back to: its notes say that going up and back between minors was never tried, and state the minimum-environment exemption — within 10.x, a minor release raises the minimum supported version of the databases and their clients, the JDK, Kotlin, or Spring Boot only when upstream no longer publishes security fixes for the old version, announced at least one minor before. Admission compares it with v9.9.0, so the notes also name every break since then; those of code that no stable version had go on the "Pre-release changes" line. Delete this bullet afterwards.

## Steps

1. **Prepare**, in one pull request, `chore(release): prepare <version>`:

   ```bash
   pnpm set-version <version>   # gradle.properties, every versioned package.json and the chart
   pnpm check:versions
   ```

   `set-version` then lists the files that still name the old version. Update those that follow the release: the pages of `documentation/docs/{en,zh}` and the package READMEs that pin a version. They move with every release of the latest line, pre-releases included. Design pages and tests keep the version they speak of.

   Audit the npm dependencies ([how](typescript/RELEASING.md#the-dependency-audit)).

   For a stable version, write the notes from [the template](typescript/RELEASE_NOTES_TEMPLATE.md) into `typescript/release-notes/v<version>.md`, to be read with this pull request; delete the file after the release.

   This pull request is the rehearsal: its CI builds, signs with a throwaway key and checks every Maven publication, builds a user's project against them, and installs the npm packages as a user does. To find out why it is red:

   ```bash
   ./gradlew publicationCheck publicationConsumerCheck   # needs gpg
   pnpm build:typescript && node .github/scripts/package-check.mjs
   ```

2. **Run the checks on the merged commit before there is a tag**, so that a red run costs no version number:

   ```bash
   gh workflow run ci.yml --ref main   # for an x.Y.0, the four above as well
   gh run list --commit <sha> --event workflow_dispatch
   ```

   `--ref main` runs `main`'s head and shares a concurrency group with nightly dispatch. If `main` moved on, push a side branch (not `release-x.y`) at the release commit and name it.

3. **Ask admission, then the owner.** A dry run on that commit, in a clone with the whole history, names all that would refuse the version, and starts nothing. For an `x.Y.0`, `--dry-run` also checks live `draft` and `triage` security advisories under an admin `gh` login (counts and severities only); the tag run checks #9899 alone. Only two reasons may be left, and both go with step 4: the GitHub release is missing, and so an `x.Y.0` names none of its breaks. Compare that list with the notes:

   ```bash
   GITHUB_REPOSITORY=Ahoo-Wang/Wow node .github/scripts/release-admission.mjs --dry-run   # [<version>]: earlier, before the commit carries it
   ```

   Show the owner its answer, the runs and the notes. Then push the tag:

   ```bash
   git tag -a v<version> <sha> -m "Release <version>" && git push origin v<version>
   ```

4. **Publish.** A stable version first gets its GitHub release as a draft; admission refuses one without notes. A draft starts nothing and nobody sees it; a release that is not a draft starts the workflow and shows the version before its parts exist.

   ```bash
   gh release create v<version> --draft --verify-tag --title "Wow <version>" --notes-file <file>   # stable only
   gh workflow run package-deploy.yml --ref v<version>
   ```

5. **Read the end.** The version is out when `release-notes` is green, not before. It publishes the draft, or creates the page of a pre-release from `.github/release-notes/prerelease.md`; there, fill in "What is in it" and keep the warnings.

**The notes** say what changed for a user, not which pull requests merged. `## Breaking` and `## Behaviour changes` are always there. Each break says who is affected and what to do. Admission lists the pull requests an `x.Y.0` forgot to name.

## What the workflow does

`package-deploy.yml` starts nothing before the step in front of it is green:

1. `admission`: the tag, versions, and table checks above.
2. `npm-pack` (including console UIs), `npm-check` and `preflight` build, sign and check everything. Until all three pass, nothing leaves.
3. `central-deploy` and `github-deploy` upload what `preflight` signed to Maven Central and GitHub Packages in parallel.
4. Once `central-deploy` passes, `npm-deploy` runs, then `images` and `chart` (without waiting on `github-deploy`). Images go to GHCR, Docker Hub and Aliyun; the chart to GHCR and Docker Hub; both sign on GHCR and Docker Hub.
5. `release-notes` waits for `github-deploy` and all read-back checks (`maven-check`, `npm-smoke`, `image-check`, `chart-check`).

The nine publishing secrets (`SIGNING_KEYID`, `SIGNING_SECRETKEY`, `SIGNING_PASSWORD`, `SONATYPE_USERNAME`, `SONATYPE_PASSWORD`, `DOCKERHUB_USERNAME`, `DOCKERHUB_TOKEN`, `ALIYUN_CR_USERNAME`, `ALIYUN_CR_TOKEN`) live exclusively in the `release` GitHub Environment (restricted to `v*` tags) and are rotated there; `npm-deploy` publishes via OIDC in the `npm-publish` environment.

`release-plan.mjs` decides from all `v*` tags where the version goes:

| | npm dist-tag | Image tags | GitHub release |
| --- | --- | --- | --- |
| Pre-release | `alpha`, `beta`, or `next` for a candidate | the version | pre-release |
| Highest stable version | `latest` | the version, `x.y`, `latest` | latest |
| Highest patch of an older line | `release-x.y` | the version, `x.y` | not latest |
| An older patch, run again | `release-x.y.z` | the version | not latest |

The chart only ever has the version. A new Maven module is published once it is in `publishedLibraries` (`build.gradle.kts`), with its first ABI dump in the same pull request; a new npm package once it is in `PUBLISHED` (`publish-npm.mjs`) and the owner has [made it known to npm](typescript/RELEASING.md#the-first-version-of-a-new-package), before the tag.

**What is out never changes.** The images and the chart are not built again once GHCR has the version. No release tag is moved or deleted: signatures and artifacts name it.

## When a step fails

On the same run, choose "Re-run failed jobs". Never start the whole run again after `central-deploy` has begun: its release step does not bear repeating. A check changes nothing that is published, so it can be run again alone at any time.

A re-run uses the code and the workflows of the tag. When those are at fault, or it fails again in the same place, or the run is older than 30 days, repair `main` and release the next version.

| What failed | What to do |
| --- | --- |
| `admission`: a run | Wait or re-run its failed jobs, then re-run `admission`. A once-failed test is a defect ([CONTRIBUTING.md](CONTRIBUTING.md#when-ci-fails)) |
| `admission`: "breaking changes … ship only in x.Y.0" | Remove a wrong label, or release `x.Y.0` |
| `admission`: notes missing, empty or omit a PR | Create or edit the draft, then re-run |
| `admission`: anything else | Follow the reason; if it needs a commit, this tag is spent—release the next version |
| `npm-pack`, `npm-check`, `preflight` | Nothing is out yet; re-run if the network failed |
| `central-deploy` | Check Sonatype staging first: if released, do not re-publish; else close/release by hand, or drop and re-run |
| `github-deploy` | GitHub Packages returns 409 for existing files, so a partial re-run stops at the first uploaded module: delete partial pre-release packages and re-run, or release the next version |
| `maven-check` | Waits 1h for Central; once `curl -sI` returns 200, re-run. If upload passed and nothing appears, investigate first |
| `npm-deploy`, `npm-smoke` | `npm-deploy` skips published versions, so re-run. See [typescript/RELEASING.md](typescript/RELEASING.md#when-npm-deploy-or-npm-smoke-fails) |
| Pushing an image or chart | Re-run: copies what is missing from GHCR |
| Push: "could not be read", 401/403 | Repository missing or private (below); if it existed, investigate first |
| Signing | Re-run: signs only what does not verify yet |
| `image-check`, `chart-check`: "is missing" | Re-run the push; if it passed, investigate first |
| "differs between the registries" | Find who moved the tag, copy GHCR's digest over it (below), re-run the check |
| "should point at", "was moved to" | Point the floating tag at the named version, re-run the check |
| "is a single-platform", "has no linux/arm64" | Image is wrong; leave it and release the next version |
| `release-notes`: "gave no digest", "is not signed" | If pushes passed, re-run this job alone |

```bash
# What anyone reads from the registries and Maven Central; changes nothing
node .github/scripts/release-published.mjs --version <version>
# An image, then the chart: never `helm push` it again, that gives another digest
docker buildx imagetools create -t <registry>/<image>:<tag> ghcr.io/ahoo-wang/<image>@<digest>
docker buildx imagetools create --prefer-index=false -t docker.io/ahoowang/wow-service:<version> ghcr.io/ahoo-wang/wow-service@<digest>
```

**A new image or chart name** needs its repositories before its first release: a registry answers 401 or 403 for one it does not know, and the push then refuses. Create them public and without a release version: on GHCR by pushing some other tag and linking the package to this repository, elsewhere in the registry's console (Aliyun makes them private). Never push a release version by hand.

## When a version that is out is bad

- **Release the next patch.** It takes the floating tags by itself.
- **Take it back first, then patch**, when it cannot be installed, hits everyone, writes wrong data or is a security problem, and the fix takes more than a few hours; also when the fix itself breaks something and has to wait for an `x.Y.0`. For npm see [typescript/RELEASING.md](typescript/RELEASING.md#taking-a-version-back). For the images, point `x.y` and `latest` back at the last good version on all three registries. Maven Central takes nothing back.
- Either way, put a warning at the top of its release page that names the version to use. Whoever has locked the bad version gets nothing from a tag that moved.
- Never delete the release, its tag or a version's image. A security problem follows [SECURITY.md](SECURITY.md).
