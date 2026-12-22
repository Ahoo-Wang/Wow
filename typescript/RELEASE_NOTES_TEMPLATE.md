<!--
Release notes for Wow v<version>. The root RELEASING.md says when they are
written and where they go. Copy everything below this comment, then:

- Replace every <placeholder>. Delete these HTML comments before you publish.
- Take the raw material from GitHub's "Generate release notes" (categories come
  from .github/release.yml; choose the last stable tag as "Previous tag"
  yourself, or the list may start at the last candidate), from `git log --first-parent --format='- %s'
  v<previous>..<commit> -- typescript/<package>` for each package, and from the
  "Breaking" and "Behaviour changes" sections of the merged pull requests'
  descriptions. Don't paste it as it is: it names PRs, not what changed for a
  user.
- "Breaking" and "Behaviour changes" are required, and they do not overlap.
  "Breaking" holds every change that breaks someone, however few: TypeScript,
  Kotlin / JVM, and under "Server behaviour" REST, storage and wire formats and
  the deployment steps a new node needs. "Behaviour changes" holds what users
  see change but does not break them (an error that becomes a 4xx, an empty
  answer instead of a 503, a template for new indices). When a pull request
  listed a change there that does break someone, move it to "Breaking" and give
  the pull request the `breaking-change` label. A patch release has no breaking
  change, because release admission refuses breaking commits in x.y.Z: write
  "None." under "Breaking". An x.Y.0 lists every breaking change, with migration
  steps; users read these sections before they move off their `~x.y` range.
- Release admission refuses an x.Y.0 whose notes do not name (`#number`,
  outside HTML comments) every pull request since the previous release that is
  marked breaking: a `!` title, a BREAKING CHANGE footer, or the
  `breaking-change` label. Name each under "Breaking"; a pre-release change
  that affects nobody goes on the "Pre-release changes" line.
- A section with nothing in it keeps its heading and says "No changes."
-->

## Highlights

<!-- Three to five lines a user would care about, the most important first. Link the docs page for each. -->

- <what a user can do now, in one sentence> ([docs](https://wow.ahoo.me/<page>))

## Breaking

<!--
One entry per breaking change. Say who is affected, then give steps a user can
follow without reading the PR. TypeScript packages first, then Kotlin/JVM.
-->

### TypeScript

#### `@ahoo-wang/<package>`: <what changed> (#<PR>)

**Affects:** <who: e.g. code that imports `X`, clients generated before <version>>

**Migrate:**

1. <step>
2. <step>

```ts
// Before
<old usage>

// After
<new usage>
```

### Kotlin / JVM

<!--
Public API, SPI (a backend, gateway or request scope a host implements or
extends), Spring bean names a host overrides, configuration keys, and checks
that now fail at startup. Source and binary breaks both count: nodes of two
versions run side by side, and libraries compiled against the previous minor run
on this one.
-->

- **<what changed>** (#<PR>). **Affects:** <who>. **Migrate:** <step>.

### Server behaviour

<!--
REST, storage and wire formats. Each change the owner approved is listed with:
what changed, who is affected, the step to take before upgrading, and what a
mixed cluster does while old and new nodes run side by side. A new privilege or
a startup step a node needs goes here too.
-->

#### <what changed> (#<PR>)

<!-- One paragraph: before, after, who notices. -->

**Before upgrading:** <step, or "nothing">.

**Mixed <previous>/<version> cluster:** <what an old node and a new node each do for the same request>.

### Pre-release changes

<!--
Breaking-marked pull requests that changed only code that was never released
(a package's first release, a module first published now). They affect
nobody; list their numbers on one line so the record is complete.
-->

<#PR, #PR, …> changed code that was not released before <version>; nothing to migrate.

## Behaviour changes

<!--
What users see change that breaks nobody: a 5xx that becomes a 4xx, an empty
answer instead of a 503, a template rule for new indices, clearer error
texts. Say whether it needs an action and, where old and new nodes answer
differently, what a mixed cluster does. A change that breaks someone goes under
"Breaking" instead.
-->

- <what changed, who notices, whether to act> (#<PR>)

## TypeScript packages

Install or upgrade with a `~<major>.<minor>` range
(see [version ranges](https://wow.ahoo.me/typescript/compatibility#version-ranges)).
The packages ship together at `<version>` and peer on each other with `~`, so
upgrade them together.

<!--
One heading for each package that `node .github/scripts/publish-npm.mjs --list`
prints. If generated code changes, tell users to regenerate:
`wow-generator generate ...`.
-->

### `@ahoo-wang/<package>`

- <feat/fix in user terms> (#<PR>)

## JVM (Maven)

<!-- Kotlin, the Spring Boot host, the backends and the other Maven modules: new features, fixes, dependency upgrades a user must know about. The Docker images and the Helm chart carry the same version. -->

- <change> (#<PR>)

## Full changelog

https://github.com/Ahoo-Wang/Wow/compare/v<previous>...v<version>
