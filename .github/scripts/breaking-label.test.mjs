/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import {
  LABEL,
  PR_FILES_LIMIT,
  breakingSurfaceFiles,
  collectPullRequestFiles,
  isBreakingBody,
  isBreakingTitle,
  isSurfaceFile,
  removedSurfaceLines,
} from './breaking-label.mjs';
import { unexplainedBreaks } from './pr-guards.mjs';
import { ROOT } from './project-version.mjs';

test('a `!` before the colon marks a breaking title', () => {
  for (const title of [
    'feat(view-engine)!: embeds never write',
    'refactor(wow-react)!: own the public hook types (refactor B1) (#3361)',
    'fix!: drop the legacy entry',
    'Feat(Wow-Client)!: upper-case type',
  ])
    assert.equal(isBreakingTitle(title), true, title);
});

test('other titles are not breaking', () => {
  for (const title of [
    'feat(view-engine): brush a stretch of a time axis',
    'ci(release): npm smoke test after publish',
    'fix: say BREAKING CHANGE in the subject is not a footer',
    'feat(scope): wow! a bang after the colon',
    'Revert "feat(x)!: y"',
    'chore(deps)!something: no colon after the bang',
    '',
  ])
    assert.equal(isBreakingTitle(title), false, title);
});

test('the label exists in the release-notes categories and the labeler workflow runs the script', () => {
  const release = readFileSync(join(ROOT, '.github/release.yml'), 'utf8');
  assert.match(release, new RegExp(`- ${LABEL}\\n`));
  const workflow = readFileSync(
    join(ROOT, '.github/workflows/pr-labeler.yml'),
    'utf8',
  );
  assert.match(workflow, /^ {6}- edited$/m, 'a retitled PR is relabelled');
  assert.match(workflow, /node \.github\/scripts\/breaking-label\.mjs/);
  assert.match(
    workflow,
    /PR_BODY: \$\{\{ github\.event\.pull_request\.body \}\}/,
  );
  // pull_request_target: the title reaches the script only through env.
  assert.doesNotMatch(workflow, /run:[^\n]*\$\{\{\s*github\.event/);
  for (const [, action] of workflow.matchAll(/uses: (\S+)/g))
    assert.match(action, /@[0-9a-f]{40}$/, `${action} is not pinned to a SHA`);
});

test('a description that declares a break is breaking', () => {
  for (const body of [
    'Goal\n\nBREAKING CHANGE: the cursor token format changed',
    '## Breaking\n\n- `QueryCapability` is an enum',
    '### Breaking (SPI)\n\nx',
    '## Breaking changes\n\n- the cursor token format changed',
    '## Breaking:\n\nx',
    '## Breaking\n\n### SPI\n\n- `QueryBackend` has four primitives',
    '## Breaking changes\n\nNone of the old tokens are accepted.',
    'Intro\r\n\r\n## Breaking\r\n\r\n- x\r\n',
    '- [x] **Breaking**: it does not, and the title has `!`.',
  ])
    assert.equal(isBreakingBody(body), true, body);
});

test('other descriptions are not breaking', () => {
  for (const body of [
    '',
    undefined,
    '- [ ] **Breaking**: it does not, and the title has `!`.',
    '## For B7 (release notes, Breaking section)',
    'Not breaking: no REST path changes.',
    '```\nBREAKING CHANGE: inside a fence\n## Breaking\n```',
    '#### Breaking at level four is a detail, not a section',
    // A breaking section that says there is nothing.
    '## Breaking changes\n\nNone.',
    '## Breaking\n\nNo\n\n## Verification\n\n- x',
    '## Breaking\n\nN/A',
    '### Breaking changes\n\n_None._\n',
    '## Breaking changes\n\nNo breaking changes.',
    '## Breaking\n\n<!-- who is affected, how to migrate -->\n\n## Changes\n\nx',
    '## Breaking\n',
    // A heading that only starts with the word.
    '### Breaking down the work\n\n1. the gate\n2. the labeler',
    '## Breaking-change policy\n\nx',
    // Behaviour changes are the release-notes section for what is not breaking.
    '## Behaviour changes\n\nA missing index answers an empty page instead of 503.',
    '## Behavior changes\n\nx',
  ])
    assert.equal(isBreakingBody(body), false, `${body}`);
});

test('a Breaking section that opens with None as a sentence of its own is not breaking, whatever follows', () => {
  // The sections of pull requests labelled by mistake, shortened.
  for (const section of [
    // #7080
    'None. A value that was refused (an unknown stage from another node) is now read; nothing that was read before changes.',
    // #7088
    "None. A build that refused a newer peer's contract now takes it with a warning.",
    // #7094
    'None. A call that stands from a `Mono`, `Flux` or `@Blocking` decide function now takes the derived request id.',
    // #7100
    'None. A topic holding a record of no value stopped every tail of the topic on the node; now it stops its own partition.',
    // #7108
    'None. The root entry gains one export, `isActionInputError` (a `+` line in `test/api/root.api.md` and `test/surface/root.txt`).',
    // #7127
    'None. A `ddl: validate` or `none` timer store whose account may only read `wow_timer_aggregate` starts serving.',
    'None: the peer range only widens.',
    'None, a wider range breaks nobody.',
    'None\n\nThe range only widens.',
    '**None.** The range only widens.',
    '_None._ The range only widens.',
    'No. The range only widens.',
    'N/A, nothing is removed.',
    'No breaking changes. The range only widens.',
  ]) {
    const body = `## Goal\n\nx\n\n## Breaking\n\n${section}\n\n## Upgrades paragraph\n\ny`;
    assert.equal(isBreakingBody(body), false, section);
  }
});

test('a Breaking section that does not open with None as a sentence still labels', () => {
  for (const section of [
    // "None" opens a longer sentence: it says what is removed.
    'None of the reports change, but `ViewStoreError.detail` is removed.',
    // #7119's form: the sentence names where nothing changes, then a
    // behaviour that now fails; it reads as a break, and a maintainer who
    // judges otherwise removes the label by hand.
    'None in the API reports or the surface lists. A command stream whose `end` gives a reason other than `complete` now fails.',
    'Nothing is removed, but `x` is renamed.',
    '- `CommandRequest.id` is `aggregateId`',
  ]) {
    const body = `## Breaking\n\n${section}\n\n## Upgrades paragraph\n\ny`;
    assert.equal(isBreakingBody(body), true, section);
  }
  // A ticked box, a footer or a breaking title still labels whatever the section says.
  assert.equal(
    isBreakingBody('## Breaking\n\nNone.\n\n- [x] **Breaking**: it does not.'),
    true,
  );
  assert.equal(
    isBreakingBody(
      '## Breaking\n\nNone.\n\nBREAKING CHANGE: the token changed',
    ),
    true,
  );
  assert.equal(isBreakingTitle('fix(client)!: x'), true);
});

test('indented, nested and tilde code fences hide sample breaking markers without swallowing prose after them (#9200)', () => {
  // Indented fence under a list item.
  const indented = [
    '## Goal',
    '',
    '- the template:',
    '',
    '  ```',
    '  ## Breaking',
    '  wow-client removes `readExact`.',
    '  BREAKING CHANGE: sample footer',
    '  - [x] **Breaking**: sample box',
    '  ```',
    '',
    '## Changes',
    '',
    'A client fix.',
  ].join('\n');
  assert.equal(isBreakingBody(indented), false);

  // Deeper indented fence under a nested list item and tilde fence.
  const deeper = [
    '- outer',
    '  - inner:',
    '',
    '    ~~~markdown',
    '    ## Breaking',
    '    removed `foo`.',
    '    ~~~',
  ].join('\n');
  assert.equal(isBreakingBody(deeper), false);

  // Four-backtick fence wrapping inner three-backtick fence(s) and ## Breaking.
  const nestedBalanced = [
    '````markdown',
    '```json',
    '{"kind": "list"}',
    '```',
    '',
    '## Breaking',
    '',
    'wow-client removes `readExact`.',
    '````',
  ].join('\n');
  assert.equal(isBreakingBody(nestedBalanced), false);

  // Odd inner three-backtick line must not close the outer four-backtick fence.
  const nestedOdd = [
    '````markdown',
    'Open a fence with:',
    '```',
    '## Breaking',
    'wow-client removes `readExact`.',
    '````',
  ].join('\n');
  assert.equal(isBreakingBody(nestedOdd), false);

  // Positive: a real ## Breaking section after an indented or nested fence still labels.
  assert.equal(
    isBreakingBody(`${indented}\n\n## Breaking\n\nRemoves \`oldApi\`.`),
    true,
  );
  assert.equal(
    isBreakingBody(`${nestedOdd}\n\n## Breaking\n\nRemoves \`oldApi\`.`),
    true,
  );

  // Positive: an inline triple-backtick code span on one line does not open a fence.
  assert.equal(
    isBreakingBody('```inline```\n\n## Breaking\n\nRemoves `oldApi`.'),
    true,
  );
});

test('the pull request template asks about breaking changes the way the labeler reads them', () => {
  const template = readFileSync(
    join(ROOT, '.github/PULL_REQUEST_TEMPLATE'),
    'utf8',
  );
  const box = template.split('\n').find(line => line.includes('**Breaking**'));
  assert.ok(box, 'the template has a breaking box');
  assert.equal(isBreakingBody(box), false, 'unticked, it does not label');
  assert.equal(isBreakingBody(box.replace('[ ]', '[x]')), true);

  // Left as it is, the template's own `## Breaking` section says there is
  // none; anything written in its place labels, the box ticked or not.
  assert.equal(isBreakingBody(template), false, 'unfilled, it does not label');
  const section = template.split('## Breaking\n')[1];
  assert.ok(section?.trimStart().startsWith('None.'));
  assert.equal(
    isBreakingBody(
      template.replace(section, section.replace('None.', 'Drops `oldApi`.')),
    ),
    true,
  );
});

const KOTLIN = 'compensation/wow-compensation-api/api/wow-compensation-api.api';
const REPORT = 'typescript/wow-client/test/api/root.api.md';
const SURFACE = 'typescript/wow-client/test/surface/root.txt';

/** A "list pull request files" entry for a modified file. */
const modified = (filename, patch) => ({
  filename,
  status: 'modified',
  deletions: patch.split('\n').filter(line => line.startsWith('-')).length,
  patch,
});

test('every committed ABI dump, API report and surface list is a surface record', () => {
  const tracked = execFileSync(
    'git',
    [
      'ls-files',
      '*/api/*.api',
      'typescript/*/test/api/*.api.md',
      'typescript/*/test/surface/*.txt',
      '*/META-INF/spring-configuration-metadata.json',
      ':!host',
      'documentation/docs/en/reference/configuration.md',
      'edge/http/src/test/resources/frozen/http-routes.json',
    ],
    { cwd: ROOT, encoding: 'utf8' },
  )
    .split('\n')
    .filter(Boolean);
  assert.ok(tracked.some(path => path.endsWith('.api')));
  assert.ok(tracked.some(path => path.endsWith('.api.md')));
  assert.ok(tracked.some(path => path.endsWith('.txt')));
  assert.ok(tracked.some(path => path.endsWith('-metadata.json')));
  assert.ok(tracked.some(path => path.endsWith('/http-routes.json')));
  for (const path of tracked) assert.equal(isSurfaceFile(path), true, path);
  // The ABI dumps (decision D216): a removed line there is labelled too.
  for (const path of [
    'api/api/api/api.api',
    'core/runtime/api/runtime.api',
    'edge/http/src/test/resources/frozen/10.1.0/http-routes.json',
  ])
    assert.equal(isSurfaceFile(path), true, path);
  for (const path of [
    'wow-api/src/main/kotlin/me/ahoo/wow/api/Identifier.kt',
    'typescript/wow-client/src/api.md',
    'typescript/wow-client/test/surface.test.ts',
    'typescript/wow-client/test/api/root.api.ts',
    'documentation/docs/en/api/index.md',
    'edge/openapi/src/test/resources/computed-inputs/manifest.json',
  ])
    assert.equal(isSurfaceFile(path), false, path);
});

test('additions only to each surface record add no label', () => {
  const files = [
    modified(
      KOTLIN,
      '@@ -3,3 +3,4 @@ public final class me/ahoo/wow/compensation/CompensationService {\n' +
        '\tpublic static final field INSTANCE Lme/ahoo/wow/compensation/CompensationService;\n' +
        '+\tpublic static final field NEW Ljava/lang/String;\n' +
        '\tpublic static final field SERVICE_ALIAS Ljava/lang/String;',
    ),
    modified(
      REPORT,
      '@@ -10,6 +10,10 @@ export interface A {\n }\n \n+// @public\n+export function added(): void;\n+\n // @public\n export interface B {',
    ),
    // The header holds no name, whatever changes in it.
    modified(
      SURFACE,
      '@@ -1,4 +1,5 @@\n-# @ahoo-wang/wow-client — 151 names, from src/index.ts.\n+# @ahoo-wang/wow-client — 152 names, from src/index.ts.\n # Written by test/publicSurface.test.ts; a change here is a change to\n value A\n+value Added\n value B',
    ),
    // A file added whole.
    {
      filename: 'view-store/wow-view-store-new/api/wow-view-store-new.api',
      status: 'added',
      deletions: 0,
      patch: '@@ -0,0 +1,2 @@\n+public final class X {\n+}',
    },
  ];
  assert.deepEqual(breakingSurfaceFiles(files), []);
});

test("an addition's surface diff adds no label: a surface list's # header and an API report's // comments are not names (#7108)", () => {
  // #7108's own diff, shortened: one export added.
  const files = [
    modified(
      'typescript/wow-view-engine/test/surface/root.txt',
      '@@ -1,4 +1,4 @@\n-# @ahoo-wang/wow-view-engine — 455 names, from src/index.ts.\n+# @ahoo-wang/wow-view-engine — 456 names, from src/index.ts.\n # Written by test/publicSurface.test.ts; a change here is a change to\n # the public surface (README「Entries」, docs/design/decisions.md D29).\n type  AbsoluteDateTimeValue\n@@ -432,6 +432,7 @@ value fitChartSlots\n value hasResult\n value inRows\n+value isActionInputError\n value isAnalysisRuntime',
    ),
    modified(
      'typescript/wow-view-engine/test/api/root.api.md',
      '@@ -2099,6 +2099,9 @@ export interface InstantRange {\n     to?: string;\n }\n \n+// @public\n+export function isActionInputError(error: unknown): error is ActionInputError;\n+\n // @public\n export function isAnalysisRuntime(runtime: ViewRuntime | null | undefined): runtime is AnalysisViewRuntime;',
    ),
  ];
  assert.deepEqual(breakingSurfaceFiles(files), []);
  // A name taken out still labels, header or not.
  assert.deepEqual(
    breakingSurfaceFiles([
      modified(
        'typescript/wow-view-engine/test/surface/root.txt',
        '@@ -1,4 +1,4 @@\n-# @ahoo-wang/wow-view-engine — 456 names, from src/index.ts.\n+# @ahoo-wang/wow-view-engine — 455 names, from src/index.ts.\n value hasResult\n-value isActionInputError\n value isAnalysisRuntime',
      ),
    ]),
    [
      {
        file: 'typescript/wow-view-engine/test/surface/root.txt',
        lines: ['value isActionInputError'],
      },
    ],
  );
});

test('one removed line in each kind of surface record adds the label', () => {
  const cases = [
    modified(
      KOTLIN,
      '@@ -3,4 +3,3 @@\n \tpublic static final field INSTANCE Lx;\n-\tpublic static final field SERVICE_ALIAS Ljava/lang/String;\n \tpublic static final field SERVICE_NAME Ljava/lang/String;',
    ),
    modified(
      REPORT,
      '@@ -10,6 +10,4 @@\n }\n \n-// @public\n-export function removed(): void;\n \n // @public',
    ),
    modified(SURFACE, '@@ -5,3 +5,2 @@\n value A\n-value Removed\n value B'),
  ];
  for (const file of cases) {
    const [result] = breakingSurfaceFiles([file]);
    assert.ok(result, file.filename);
    assert.equal(result.file, file.filename);
    assert.ok(result.lines.length >= 1, file.filename);
  }
});

const CACHE =
  'extensions/cocache/src/main/resources/META-INF/spring-configuration-metadata.json';
const RELAY =
  'platform/console-relay/src/main/resources/META-INF/spring-configuration-metadata.json';
const OPS =
  'platform/ops/ops-server/src/main/resources/META-INF/spring-configuration-metadata.json';
const HOST =
  'host/spring-boot/src/main/resources/META-INF/spring-configuration-metadata.json';
const KEYS = 'documentation/docs/en/reference/configuration.md';
const ROUTES = 'edge/http/src/test/resources/frozen/http-routes.json';

test('a configuration key, a route or a header taken out or renamed adds the label', () => {
  for (const [file, patch, gone] of [
    // #10297's own page, whose title and body said nothing.
    [
      KEYS,
      '@@ -330,9 +330,2 @@\n ## `wow.http`\n-## `wow.http.direct-ingress`\n-\n-| Key | Type | Default | Description |\n-| --- | --- | --- | --- |\n-| `wow.http.direct-ingress.enabled` | `Boolean` | `false` | Whether it runs. |\n-',
      'wow.http.direct-ingress.enabled',
    ],
    // Below a map: only the page has it.
    [
      KEYS,
      '@@ -700,2 +700,2 @@\n-| `wow.stores.<name>.database` | `String` |  | The database. |\n+| `wow.stores.<name>.schema` | `String` |  | The database. |',
      'wow.stores.<name>.database',
    ],
    [
      CACHE,
      '@@ -7,3 +7,3 @@\n   "properties" : [ {\n-    "name" : "wow.cocache.publish",\n+    "name" : "wow.cocache.published",\n     "type" : "java.util.List<java.lang.String>",',
      'wow.cocache.publish',
    ],
    [
      ROUTES,
      '@@ -16,3 +16,2 @@\n     "DELETE /shop/basket" : "a",\n-    "GET /wow/manifest" : "wow.manifest",\n     "GET /wow/openapi" : "wow.openapi",',
      '"GET /wow/manifest" : "wow.manifest"',
    ],
    [
      ROUTES,
      '@@ -61,1 +61,1 @@\n-    "registered" : [ "GET /wow/internal/members", "GET /wow/node/standby" ],\n+    "registered" : [ "GET /wow/node/standby", "POST /wow/internal/parked" ],',
      '"registered" : "GET /wow/internal/members"',
    ],
  ])
    assert.deepEqual(
      breakingSurfaceFiles([modified(file, patch)]),
      [{ file, lines: [gone] }],
      gone,
    );
});

test('one more key or route, one that moved, a group, or other words add no label', () => {
  for (const [why, files] of [
    [
      '#9530: a route more, in a list on one line',
      {
        [ROUTES]:
          '@@ -53,3 +53,4 @@\n       "forward" : "/wow/internal/forward",\n+      "parked" : "/wow/internal/parked",\n       "signals" : "/wow/internal/signals",\n-    "registered" : [ "GET /wow/node/standby", "POST /wow/internal/forward" ],\n+    "registered" : [ "GET /wow/node/standby", "POST /wow/internal/forward", "POST /wow/internal/parked" ],',
      },
    ],
    [
      '#9528: keys that moved to another module, with their group',
      {
        [OPS]:
          '@@ -1,12 +1,4 @@\n {\n-  "groups" : [ {\n-    "name" : "wow.console",\n-    "type" : "me.ahoo.wow.platform.console.ConsoleProperties",\n-  } ],\n-  "properties" : [ {\n-    "name" : "wow.console.view-store.enabled",\n-    "type" : "java.lang.Boolean",\n-  } ]\n+  "groups" : [ ],\n+  "properties" : [ ]\n }',
        [RELAY]:
          '@@ -0,0 +1,6 @@\n+  "properties" : [ {\n+    "name" : "wow.console.view-store.enabled",\n+    "type" : "java.lang.Boolean",\n+  } ]',
      },
    ],
    [
      'fe4f4be2fd: groups of the host, whose keys stay',
      {
        [HOST]:
          '@@ -5,6 +5,2 @@\n   }, {\n-    "name" : "wow.clickhouse.dataset",\n-    "type" : "me.ahoo.wow.clickhouse.ClickHouseProperties$Query",\n-  }, {\n-    "name" : "wow.clickhouse.sink",\n     "type" : "me.ahoo.wow.clickhouse.sink.ClickHouseSinkProvider",',
      },
    ],
    [
      'a group renamed in another module',
      {
        [CACHE]:
          '@@ -2,3 +2,3 @@\n   "groups" : [ {\n-    "name" : "wow.cocache",\n+    "name" : "wow.cache",\n     "type" : "me.ahoo.wow.cocache.WowCoCacheProperties",',
      },
    ],
    [
      'other words, another default and one more key',
      {
        [KEYS]:
          '@@ -10,1 +10,2 @@\n-| `wow.ddl` | `Ddl` | `auto` | How the stores manage. |\n+| `wow.ddl` | `Ddl` | `validate` | How each store manages. |\n+| `wow.more` | `String` |  | More. |',
        [CACHE]:
          '@@ -12,4 +12,7 @@\n     "name" : "wow.cocache.ttl",\n-    "description" : "How long.",\n+    "description" : "How long it lives.",\n-  } ]\n+  }, {\n+    "name" : "wow.cocache.size",\n+    "type" : "java.lang.Integer"\n+  } ]',
      },
    ],
    [
      'a header behind the last one, which gives that a comma',
      {
        [ROUTES]:
          '@@ -13,3 +13,4 @@\n     "etag" : "ETag",\n-    "rebuilding" : "Wow-Rebuilding"\n+    "rebuilding" : "Wow-Rebuilding",\n+    "more" : "Wow-More"\n   },',
      },
    ],
    [
      '4-column -> 5-column Level column addition and Tuning/Experimental -> Promised promotions',
      {
        [KEYS]:
          '@@ -10,3 +10,3 @@\n-| `wow.ddl` | `Ddl` | `auto` | How the stores manage. |\n+| `wow.ddl` | Tuning | `Ddl` | `auto` | How the stores manage. |\n-| `wow.foo` | Tuning | `Duration` | `PT5S` | Foo. |\n+| `wow.foo` | Promised | `Duration` | `PT5S` | Foo. |\n-| `wow.bar` | Experimental | `Boolean` | `false` | Bar. |\n+| `wow.bar` | Promised | `Boolean` | `false` | Bar. |',
        [CACHE]:
          '@@ -12,4 +12,4 @@\n     "name" : "wow.cocache.ttl",\n     "type" : "java.time.Duration",\n-    "description" : "How long. Tuning: may change or be removed in a 10.x minor release.",\n+    "description" : "How long.",',
      },
    ],
  ])
    assert.deepEqual(
      breakingSurfaceFiles(
        Object.entries(files).map(([file, patch]) => modified(file, patch)),
      ),
      [],
      why,
    );
});

/** Where a minor keeps routes of its own, and a pull request's entry that adds them. */
const routesOf = release => ROUTES.replace('frozen/', `frozen/${release}/`);
const addedRoutes = (release, text) => {
  const lines = text.trimEnd().split('\n');
  const patch = [
    `@@ -0,0 +1,${lines.length} @@`,
    ...lines.map(line => `+${line}`),
  ].join('\n');
  return { ...modified(routesOf(release), patch), status: 'added' };
};

test('the routes of a new minor are judged by those they take the place of, though their own diff only adds', () => {
  const flat = readFileSync(join(ROOT, ROUTES), 'utf8');
  /** `text` with `to` in the place of `from`, which has to be there once. */
  const swap = (text, from, to) => {
    assert.equal(text.split(from).length, 2, from);
    return text.replace(from, () => to);
  };
  const manifest = '    "GET /wow/manifest" : "wow.manifest",\n';
  const more = swap(
    flat,
    manifest,
    `${manifest}    "GET /wow/more" : "wow.more",\n`,
  );
  const none = '## Breaking\n\nNone.';
  // The control: all there was, and a route more, in the public list or the one on a single line.
  const last = '"POST /wow/node/activate" ]';
  for (const text of [
    flat,
    more,
    swap(more, last, `"POST /wow/node/a", ${last}`),
  ]) {
    const files = [addedRoutes('10.1.0', text)];
    assert.deepEqual(breakingSurfaceFiles(files), []);
    assert.deepEqual(unexplainedBreaks(files, none), []);
  }

  for (const [gone, ...lines] of [
    [
      '"GET /wow/internal/members", ',
      '"registered" : "GET /wow/internal/members"',
    ],
    [manifest, '"GET /wow/manifest" : "wow.manifest"'],
    ['    "call" : "Wow-Call",\n', '"call" : "Wow-Call"'],
    // The node stands in other answers as well, and each counts by itself.
    [
      '      "node" : "node-1",\n      "standby" : false,\n',
      '"node" : "node-1"',
      '"standby" : false',
    ],
  ]) {
    // What is new does not make up for what is gone.
    const files = [addedRoutes('10.1.0', swap(more, gone, ''))];
    const expected = [{ file: routesOf('10.1.0'), lines }];
    assert.deepEqual(breakingSurfaceFiles(files), expected, gone);
    // PR Safety asks the body for a word on it.
    assert.deepEqual(unexplainedBreaks(files, none), expected, gone);
    const told = '## Breaking\n\nIt goes: nobody called it.';
    assert.deepEqual(unexplainedBreaks(files, told), [], gone);
  }
});

test('the routes of a new minor take the place of the highest one below it, and count as a break when either cannot be read', () => {
  const root = mkdtempSync(join(tmpdir(), 'routes-'));
  const routes = (...names) =>
    [
      '{',
      '  "public_routes" : {',
      names.map(name => `    "GET /${name}" : "${name}"`).join(',\n'),
      '  }',
      '}\n',
    ].join('\n');
  const freeze = (path, ...names) => {
    mkdirSync(dirname(join(root, path)), { recursive: true });
    writeFileSync(join(root, path), routes(...names));
  };
  const lost = file =>
    breakingSurfaceFiles([file], { root }).flatMap(({ lines }) => lines);
  const lostBy = (release, ...names) =>
    lost(addedRoutes(release, routes(...names)));
  try {
    // Nothing to compare with does not mean that nothing is lost.
    assert.equal(lostBy('10.1.0', 'a').length, 1);
    freeze(ROUTES, 'a');
    assert.deepEqual(lostBy('10.1.0', 'a', 'b'), []);
    freeze(routesOf('10.1.0'), 'a', 'b');
    assert.deepEqual(lostBy('10.2.0', 'a', 'b', 'c'), []);
    assert.deepEqual(lostBy('10.2.0', 'a', 'c'), ['"GET /b" : "b"']);
    // By number and not by letter, and neither a higher one, a patch's nor an empty directory.
    freeze(routesOf('10.9.0'), 'a', 'nine');
    freeze(routesOf('10.10.0'), 'a', 'ten');
    freeze(routesOf('10.10.1'), 'a', 'patch');
    mkdirSync(join(root, dirname(routesOf('10.11.0'))));
    assert.deepEqual(lostBy('10.12.0', 'a'), ['"GET /ten" : "ten"']);
    assert.deepEqual(lostBy('10.10.0', 'a'), ['"GET /nine" : "nine"']);
    assert.deepEqual(lostBy('10.2.0', 'a', 'b'), []);
    assert.deepEqual(lostBy('10.1.0', 'a'), []);

    // GitHub leaves out the patch of a very large file.
    const unread = {
      ...addedRoutes('10.2.0', routes('a', 'b')),
      patch: undefined,
    };
    assert.equal(lost(unread).length, 1);
    assert.equal(unexplainedBreaks([unread], 'x').length, 1);
    // One that stands already is judged by its own diff.
    const patch = '@@ -3,2 +3,3 @@\n     "GET /a" : "a",\n+    "GET /c" : "c",';
    assert.deepEqual(lost(modified(routesOf('10.2.0'), patch)), []);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('demoting a Promised configuration key to Tuning or Experimental adds the label (#10497)', () => {
  for (const [file, patch, expected] of [
    [
      KEYS,
      '@@ -10,1 +10,1 @@\n-| `wow.ddl` | Promised | `Ddl` | `auto` | Policy. |\n+| `wow.ddl` | Tuning | `Ddl` | `auto` | Policy. |',
      'wow.ddl (Promised -> Tuning)',
    ],
    [
      KEYS,
      '@@ -10,1 +10,1 @@\n-| `wow.ddl` | Promised | `Ddl` | `auto` | Policy. |\n+| `wow.ddl` | Experimental | `Ddl` | `auto` | Policy. |',
      'wow.ddl (Promised -> Experimental)',
    ],
    [
      CACHE,
      '@@ -12,4 +12,4 @@\n     "name" : "wow.cocache.ttl",\n     "type" : "java.time.Duration",\n-    "description" : "How long.",\n+    "description" : "How long. Tuning: may change or be removed in a 10.x minor release.",',
      'wow.cocache.ttl (Promised -> Tuning)',
    ],
    [
      CACHE,
      '@@ -12,4 +12,4 @@\n     "name" : "wow.cocache.ttl",\n     "type" : "java.time.Duration",\n-    "description" : "How long.",\n+    "description" : "How long. Experimental: may change or be removed in a 10.x minor release.",',
      'wow.cocache.ttl (Promised -> Experimental)',
    ],
  ])
    assert.deepEqual(
      breakingSurfaceFiles([modified(file, patch)]),
      [{ file, lines: [expected] }],
      expected,
    );
  // A Promised key moved from a module to the host (or vice versa) as Tuning is still caught.
  assert.deepEqual(
    breakingSurfaceFiles([
      modified(
        CACHE,
        '@@ -12,5 +12,0 @@\n-    "name" : "wow.cocache.ttl",\n-    "type" : "java.time.Duration",\n-    "description" : "How long.",',
      ),
      modified(
        KEYS,
        '@@ -10,0 +10,1 @@\n+| `wow.cocache.ttl` | Tuning | `Duration` | `PT1M` | How long. |',
      ),
    ]),
    [{ file: CACHE, lines: ['wow.cocache.ttl (Promised -> Tuning)'] }],
  );
  // Removing a key reports its compatibility level so reviewers can tell Promised from Tuning/Experimental.
  assert.deepEqual(
    breakingSurfaceFiles([
      modified(
        KEYS,
        '@@ -10,2 +10,0 @@\n-| `wow.ddl` | Promised | `Ddl` | `auto` | Policy. |\n-| `wow.executor.max-in-flight` | Tuning | `Integer` | `4096` | Knob. |',
      ),
    ]),
    [
      {
        file: KEYS,
        lines: [
          'wow.ddl (Promised, removed)',
          'wow.executor.max-in-flight (Tuning, removed)',
        ],
      },
    ],
  );
});

test('a group of the metadata is told from a key by its type', () => {
  const tracked = execFileSync('git', ['ls-files', '*-metadata.json'], {
    cwd: ROOT,
    encoding: 'utf8',
  })
    .split('\n')
    .filter(isSurfaceFile);
  assert.ok(tracked.length >= 6 && !tracked.includes(HOST));
  for (const path of tracked) {
    const { groups, properties } = JSON.parse(
      readFileSync(join(ROOT, path), 'utf8'),
    );
    const bound = ({ type }) => /^[^<]*Properties/.test(type);
    assert.ok(groups.every(bound) && !properties.some(bound), path);
  }
});

test('a changed signature is a -/+ pair, and its removed half counts', () => {
  const report = modified(
    REPORT,
    '@@ -20,3 +20,3 @@\n // @public\n-export function query(id: string): Promise<View>;\n+export function query(id: string, options?: QueryOptions): Promise<View>;\n ',
  );
  assert.deepEqual(removedSurfaceLines(report), [
    'export function query(id: string): Promise<View>;',
  ]);
  // A default-valued parameter still changes the JVM signature.
  const kotlin = modified(
    KOTLIN,
    '@@ -9,1 +9,1 @@\n-\tpublic fun <init> (Ljava/lang/String;)V\n+\tpublic fun <init> (Ljava/lang/String;I)V',
  );
  assert.equal(removedSurfaceLines(kotlin).length, 1);
});

test('re-indented or moved lines and blank lines do not count', () => {
  const file = modified(
    REPORT,
    '@@ -1,8 +1,8 @@\n' +
      '-    field(name: string): Field;\n' +
      '+  field(name: string):   Field;\n' +
      '-export interface A {}\n' +
      '-\n' +
      ' export interface B {}\n' +
      '+export interface A {}',
  );
  assert.deepEqual(removedSurfaceLines(file), []);
  // TSDoc added to a declaration: only the report's comment changes.
  const documented = modified(
    REPORT,
    '@@ -1,2 +1,2 @@\n-// @public (undocumented)\n+// @public @deprecated\n export const a: number;',
  );
  assert.deepEqual(removedSurfaceLines(documented), []);
  // The words of its TSDoc, which some reports carry (#10586).
  const reworded = modified(
    REPORT,
    '@@ -1,3 +1,3 @@\n-/** Opens.\n- * along. */\n+/** Opens it. */\n export const a: number;',
  );
  assert.deepEqual(removedSurfaceLines(reworded), []);
  // A line that appears twice and comes back once still lost one copy.
  const twice = modified(
    SURFACE,
    '@@ -1,2 +1,1 @@\n-value A\n-value A\n+value A',
  );
  assert.deepEqual(removedSurfaceLines(twice), ['value A']);
});

test('renamed, moved and deleted surface records are judged by their lines', () => {
  // Same content under a new path (a module moved): nothing removed.
  assert.deepEqual(
    removedSurfaceLines({
      filename: 'view-store/wow-view-store-api/api/wow-view-store-api.api',
      previous_filename: 'wow-view-store-api/api/wow-view-store-api.api',
      status: 'renamed',
      deletions: 0,
    }),
    [],
  );
  // Renamed with a removal: the removal counts.
  assert.deepEqual(
    removedSurfaceLines({
      filename: 'typescript/wow-client/test/surface/index.txt',
      previous_filename: SURFACE,
      status: 'renamed',
      deletions: 1,
      patch: '@@ -5,3 +5,2 @@\n value A\n-value Removed\n value B',
    }),
    ['value Removed'],
  );
  // Moved out of the surface paths: still judged, since the old path was one.
  assert.equal(
    removedSurfaceLines({
      filename: 'typescript/wow-client/docs/old-root.api.md',
      previous_filename: REPORT,
      status: 'renamed',
      deletions: 1,
      patch: '@@ -1,2 +1,1 @@\n-export const gone: number;\n // @public',
    }).length,
    1,
  );
  // A deleted record removes every declaration.
  assert.deepEqual(
    removedSurfaceLines({
      filename: REPORT,
      status: 'removed',
      deletions: 2,
      patch: '@@ -1,2 +0,0 @@\n-// @public\n-export const gone: number;',
    }),
    ['export const gone: number;'],
  );
  // No patch (too large for GitHub to show): any deletion counts.
  assert.equal(
    removedSurfaceLines({ filename: KOTLIN, status: 'modified', deletions: 4 })
      .length,
    1,
  );
  assert.deepEqual(
    removedSurfaceLines({ filename: KOTLIN, status: 'modified', deletions: 0 }),
    [],
  );
});

test('removed lines in other files add no label', () => {
  assert.deepEqual(
    breakingSurfaceFiles([
      modified(
        'typescript/wow-client/src/index.ts',
        '@@ -1 +0,0 @@\n-export const x = 1;',
      ),
      modified('wow-core/src/main/kotlin/A.kt', '@@ -1 +0,0 @@\n-fun a() {}'),
    ]),
    [],
  );
});

test('the labeler workflow can read the pull request diff', () => {
  const workflow = readFileSync(
    join(ROOT, '.github/workflows/pr-labeler.yml'),
    'utf8',
  );
  // The file list comes from the REST API with the job token; the PR's
  // code is never checked out (pull_request_target).
  assert.match(workflow, /^ {6}- synchronize$/m, 'a new push is relabelled');
  assert.match(workflow, /GH_TOKEN: \$\{\{ github\.token \}\}/);
  // The base's frozen routes are: those of a new minor are compared with them.
  const [, paths] = /sparse-checkout: \|\n((?: {12}\S+\n)+)/.exec(workflow);
  assert.deepEqual(paths.trim().split(/\s+/), [
    '.github/scripts',
    dirname(ROUTES),
  ]);
  assert.doesNotMatch(
    workflow,
    /ref: \$\{\{ github\.event\.pull_request\.head/,
  );
});

test('collectPullRequestFiles reports truncation when a PR exceeds the 3,000-file API cap (#9981)', () => {
  const fullPage = page =>
    Array.from({ length: 100 }, (_, i) => ({
      filename: `file-${(page - 1) * 100 + i}.txt`,
    }));

  const exact = collectPullRequestFiles(fullPage, PR_FILES_LIMIT);
  assert.equal(exact.files.length, PR_FILES_LIMIT);
  assert.equal(exact.truncated, false);

  const over = collectPullRequestFiles(fullPage, PR_FILES_LIMIT + 1);
  assert.equal(over.files.length, PR_FILES_LIMIT);
  assert.equal(over.truncated, true);
  assert.equal(over.totalFiles, PR_FILES_LIMIT + 1);

  // Unknown totalFiles with a full page 30 is conservatively treated as truncated.
  const unknown = collectPullRequestFiles(fullPage);
  assert.equal(unknown.files.length, PR_FILES_LIMIT);
  assert.equal(unknown.truncated, true);

  // Short PR (< 100 files) stops on page 1 and is not truncated.
  let calls = 0;
  const small = collectPullRequestFiles(page => {
    calls++;
    assert.equal(page, 1);
    return [{ filename: 'a.txt' }];
  }, 1);
  assert.equal(calls, 1);
  assert.equal(small.truncated, false);
});
