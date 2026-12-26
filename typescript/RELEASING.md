# Releasing the npm packages

What only npm needs. How a version is chosen, what it must have passed (admission), the order of a release, its notes, and what to do when any other step fails are in the root [RELEASING.md](../RELEASING.md), which wins over this page.

"The packages" are the ones `node .github/scripts/publish-npm.mjs --list` prints. They go out together and are taken back together: they peer on each other at `~<version>`, so one that is left behind asks for a `wow-client` its neighbours no longer bring.

## Who may publish

**`npm-deploy` publishes every release version.** One published by hand has no provenance, is out before its checks have passed, and stays unchecked: `npm-deploy` skips what npm already has and does not compare it with the tarball that was tested.

- There is no npm token, and none is to be added. npm trusts three names together: this repository, the workflow file `package-deploy.yml` and the environment `npm-publish`, which admits `v*` tags only. They are written down at npm as well, once for each package. Before you rename one, or publish from another workflow, every package needs the new trust: no pull request shows the mistake, and the release that does already has its version on Maven Central. Add it at most two days before that release, because npm drops a trust that has published nothing by then.
- Everything else at npm (a dist-tag, a deprecation, a package's settings) takes a one-time code from the owner's account. A session prepares the commands; the owner runs them.

## The first version of a new package

npm lets a workflow publish only a package that already exists and trusts it. See to both before the first tag that carries the package: `admission` refuses any package npm does not know yet, before anything is out, and a missing or expired trust still stops `npm-deploy`. In an empty folder whose `package.json` holds only the `name` and `"version": "0.0.0"`, the owner runs, with npm 11.15 or later:

```bash
npm login
npm publish --access public
npm trust github @ahoo-wang/<package> --repo Ahoo-Wang/Wow --file package-deploy.yml --env npm-publish --allow-publish
```

Then, in the package's settings on npmjs.com, under Publishing access, choose "Require two-factor authentication and disallow tokens".

- **No earlier than two days before the release**: a trust that has published nothing by then expires, and has to be deleted and made again.
- `0.0.0` only holds the name. Never use a release version for it: the real one then comes from the workflow, checked and with provenance. npm gives a package's first version the dist-tag `latest`, whatever you ask for, so a plain `npm install` finds the empty one until the first stable release.
- If a release has already stopped at the package, do the same and re-run its failed jobs.

## The dependency audit

On the commit of the release pull request:

```bash
pnpm install --frozen-lockfile
pnpm audit --prod                                        # what the packages, the apps and the site run on
pnpm --filter './typescript/wow-*' why --prod <module>   # which package brings it to users, at which version
```

Ask `why` about every module the audit names: the audit shows a sample path for each finding, which may be an app's and hide a package's. No output means that no package brings it.

- The release pull request says for each finding what it means for users, and whether you upgrade, show that it cannot be reached, or accept it. Weigh it before you upgrade.
- An entry under `overrides` in `pnpm-workspace.yaml` mends this repository alone. A user's install resolves the ranges in our `package.json` afresh: when the repaired version is inside the range, new installs already get it and only the lockfile is to be updated; when it is not, the range has to move.
- The peers (fetcher, React and the like) are the user's own and are not part of this.

## When `npm-deploy` or `npm-smoke` fails

**`npm-deploy`** publishes one package after another. However far it got, re-run it: it goes on with the same tarballs. When npm refuses one package only, look at that package's trust: it is missing, has expired, or names something else.

**`npm-smoke`** changes nothing. By then the images and the chart are going out too. What its message says decides:

- `the registry does not serve …`: npm is slow; it has had half an hour. Re-run once `npm view <package>@<version> version` answers. If it never does, read the log of `npm-deploy`.
- `the registry does not serve the tarballs of …`: re-run once `curl -sI` on the address it names answers 200.
- `the tarball of …, answered …`: waiting does not help. Find out why first.
- `dist-tag … is …, not …`: the version is out, but an install by that tag gets another one. Find out who moved the tag, put it right as below, re-run. After you took the version back it is meant to fail: leave it red.
- Anything else (an install, an import, a type, a command): the version is out and broken, so take it back. The same check passed on the same files in `npm-check`: look first at what a dependency released in between.

## Taking a version back

The root page says [when to take a version back and when only to patch](../RELEASING.md#when-a-version-that-is-out-is-bad). A fault on the JVM side alone leaves the packages where they are. Where you only patch, deprecate the bad version too, once the patch is out.

At npm it takes both of these. Moving the dist-tag changes only what is installed from now on; the deprecation is what someone who has locked the bad version gets to see. The owner runs, on a checkout of the bad version's tag, what follows. `TAG` is the dist-tag the bad version got; go on past the first loop only if every package has `PREV`; an empty reason undoes a deprecation.

```bash
BAD=10.1.1 PREV=10.1.0 TAG=latest
REASON="Broken: <one line>. Use $PREV or a later patch."
list() { node .github/scripts/publish-npm.mjs --list; }
npm login
for p in $(list); do npm view "$p@$PREV" version; npm dist-tag ls "$p"; done
for p in $(list); do npm dist-tag add "$p@$PREV" "$TAG"; done
for p in $(list); do npm deprecate "$p@$BAD" "$REASON"; done
for p in $(list); do npm dist-tag ls "$p"; done
```

- **Never unpublish.** The number is spent for good, and every lockfile that names it stops installing. Only a leaked secret or malicious content is a reason; then also write to npm's support and follow [SECURITY.md](../SECURITY.md).
- **A bad pre-release**: publish the next one and deprecate the bad one. Move its tag back only when that cannot wait.
- **No good version to go back to**: `latest` cannot be removed and never points at a pre-release, so only deprecate, and patch at once. A `release-x.y` can go: `npm dist-tag rm <package> release-x.y`; the next patch of the line makes it again.
- **The next patch takes the tag back by itself**, because `publish-npm.mjs` goes by the highest `v*` tag and not by what npm says. For the same reason a patch of an older line does not get `latest`, even while you have it pointed at that line: move it by hand again.

## Peer ranges

A published range is a promise. What may be a peer, and when a bound may move, is in [AGENTS.md](AGENTS.md); the ranges, with the reasons for their lower bounds, are under `peers` in `pnpm-workspace.yaml`. Widening one breaks nobody, so a patch may do it, once our tests have run on what it takes in.

**CI tests the lower bound of the fetcher peers alone** (the `fetcher-floor` job). Every other peer (React, React Router, Base UI, lucide-react, react-error-boundary, mingo) is only tested at a recent version. So a change that uses something newer than its lower bound has, or updates a dependency that has React as a peer itself (dnd-kit, react-markdown, react-grid-layout), tries the lower bounds in the same pull request: in a project outside this repository, install the packed packages with every peer at exactly its lower bound, render a view and a hook on the server and in a browser DOM, and compile without `skipLibCheck`. What fails there is either not used, or raises the bound, which only an `x.Y.0` may do.
