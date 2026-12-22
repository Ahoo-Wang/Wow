/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import {
  chmodSync,
  existsSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, test } from 'node:test';
import { ROOT } from './project-version.mjs';
import { permissionsOf, workflowJobs } from './test-support/workflow-jobs.mjs';

// The `allow-large-removal` label lifts PR Safety's 10% removal rule on a
// pull request a reviewer has confirmed is a deliberate cleanup. Only a
// maintainer applies it, by hand; nothing in the repository may apply it.

const LABEL = 'allow-large-removal';

const SCRIPT = join(ROOT, '.github/scripts/pr-safety.sh');

const read = file => readFileSync(join(ROOT, file), 'utf8');

test('pr-safety.sh passes its own self-test', () => {
  // PR Safety runs the base's script, so a pull request that edits the script
  // is only exercised by this test.
  const output = execFileSync('bash', [SCRIPT, '--self-test'], {
    encoding: 'utf8',
  });
  assert.match(output, /PR safety self-test passed\./);
});

test('PR Safety re-runs on a push, on an edited body and on a label', () => {
  const workflow = read('.github/workflows/pr-safety.yml');
  const types = /^ {4}types: \[(.*)\]$/m.exec(workflow);
  assert.ok(types, 'pull_request_target types');
  // The review line is in the body, and allow-large-removal is a label.
  for (const type of [
    'opened',
    'synchronize',
    'edited',
    'labeled',
    'unlabeled',
  ])
    assert.ok(types[1].split(/,\s*/).includes(type), type);
});

test('PR Safety cancels no run of its own', () => {
  // A required check whose latest run is cancelled blocks the pull request
  // with every check green: two label events a moment apart did that while
  // the workflow had a concurrency group (#9144, #9169).
  const workflow = read('.github/workflows/pr-safety.yml');
  assert.doesNotMatch(workflow, /^concurrency:/m);
  assert.doesNotMatch(workflow, /^\s*cancel-in-progress:/m);
});

test(`no labeler, workflow or script applies ${LABEL}`, () => {
  const scripts = readdirSync(join(ROOT, '.github/scripts'))
    .filter(name => name.endsWith('.mjs') && !name.endsWith('.test.mjs'))
    .map(name => `.github/scripts/${name}`);
  // pr-safety.yml only reads (`pull-requests: read`); it cannot label.
  const workflows = readdirSync(join(ROOT, '.github/workflows'))
    .filter(name => /\.ya?ml$/.test(name) && name !== 'pr-safety.yml')
    .map(name => `.github/workflows/${name}`);
  for (const file of ['.github/labeler.yml', ...workflows, ...scripts])
    assert.ok(
      !read(file).includes(LABEL),
      `${file} names ${LABEL}: only a maintainer applies it, by hand`,
    );
});

test('PR Safety runs none of the pull request, and puts none of it into a command', () => {
  const workflow = read('.github/workflows/pr-safety.yml');
  assert.match(
    workflow,
    /^permissions:\n {2}contents: read\n {2}pull-requests: read\n\n/m,
  );
  assert.deepEqual(
    [...workflow.matchAll(/\$\{\{\s*([^}]+?)\s*\}\}/g)].map(([, name]) => name),
    [
      'github.event.pull_request.base.sha',
      'github.token',
      'github.repository',
      'github.event.pull_request.number',
    ],
  );
});

// ---- The lists ----

/** An array of the script, as the regular expressions it holds. */
function listOf(name) {
  const block = new RegExp(`^${name}=\\(\\n([\\s\\S]*?)^\\)$`, 'm').exec(
    readFileSync(SCRIPT, 'utf8'),
  );
  assert.ok(block, name);
  return [...block[1].matchAll(/^ {2}'(.+)'$/gm)].map(([, entry]) => entry);
}

const TRACKED = execFileSync('git', ['ls-files', '-z'], {
  cwd: ROOT,
  encoding: 'utf8',
  maxBuffer: 1 << 26,
})
  .split('\0')
  .filter(Boolean);

test('each entry of a list still names a file that exists', () => {
  // A directory that moves would otherwise leave its list without a word.
  const lists = {
    PUBLISHED_MAIN: 3,
    IRREVERSIBLE: 8,
    IRREVERSIBLE_FROM_10_0_0: 5,
    UNSEEN: 11,
    PUBLISHING_WORKFLOWS: 1,
    RULERS: 9,
    CI_BUILD_DEPLOYMENT: 6,
    NOT_COUNTED: 3,
    SIZE_LIMITS: 8,
  };
  for (const [name, least] of Object.entries(lists)) {
    const entries = listOf(name).map(entry =>
      name === 'SIZE_LIMITS' ? entry.replace(/^\d+ /, '') : entry,
    );
    // The control: a list this test cannot read is not an empty one.
    assert.ok(entries.length >= least, `${name}: ${entries.length} entries`);
    for (const entry of entries)
      assert.ok(
        TRACKED.some(file => new RegExp(entry).test(file)),
        `${name}: ${entry} matches no tracked file`,
      );
  }
});

test('published main code is what AGENTS.md calls so', () => {
  const row = /^\| Published main code: ([^;]+);/m.exec(read('AGENTS.md'));
  assert.ok(row, 'AGENTS.md names the published main code');
  const named = [...row[1].matchAll(/`([^`]+)`/g)].map(([, name]) => name);
  assert.ok(named.includes('core') && named.includes('typescript/wow-*'));
  const jvm = /^\^\(([\w|]+)\)/.exec(listOf('PUBLISHED_MAIN')[0])[1].split('|');
  assert.deepEqual([...jvm, 'typescript/wow-*'].sort(), named.sort());
});

test('the workflows that publish or hold a secret are the listed ones', () => {
  const listed = new RegExp(listOf('PUBLISHING_WORKFLOWS')[0]);
  const found = readdirSync(join(ROOT, '.github/workflows')).filter(file =>
    Object.entries(workflowJobs(file)).some(
      ([name, { body }]) =>
        // Its id-token reaches Codecov alone (pull-request-tokens.test.mjs).
        `${file}:${name}` !== 'ci.yml:coverage' &&
        (/secrets(?:\.(?!GITHUB_TOKEN\b)|:)/.test(body) ||
          /(?:packages|pages|id-token):\s*['"]?write|write-all/.test(
            permissionsOf(body, 4) ?? '',
          )),
    ),
  );
  assert.ok(found.includes('package-deploy.yml'));
  assert.deepEqual(
    found.map(file => `.github/workflows/${file}`),
    TRACKED.filter(file => listed.test(file)),
  );
});

test('every rule file has a limit, and one file is without for as long as a test makes it grow', () => {
  const limits = listOf('SIZE_LIMITS').map(entry => {
    const [, bytes, path] = /^(\d+) (.+)$/.exec(entry);
    return { bytes: Number(bytes), path: new RegExp(path) };
  });
  const limitOf = file => limits.find(({ path }) => path.test(file))?.bytes;
  for (const file of TRACKED.filter(name => /(^|\/)AGENTS\.md$/.test(name)))
    assert.ok(limitOf(file), file);
  assert.equal(limitOf('AGENTS.md'), 16384);
  assert.equal(limitOf('typescript/wow-client/AGENTS.md'), 8192);
  assert.equal(limitOf('documentation/designs/10-security.md'), 20480);
  assert.equal(
    limitOf('documentation/designs/2026-12-15-dataset-insights-design.md'),
    undefined,
  );
  assert.equal(
    limitOf('typescript/wow-view-engine/AGENTS.md') > 8192,
    existsSync(
      join(ROOT, 'typescript/wow-view-engine/test/agentsStructure.test.ts'),
    ),
    'agentsStructure.test.ts is gone: delete the entry of typescript/wow-view-engine/AGENTS.md in SIZE_LIMITS',
  );
});

// ---- The review line ----

/** Asks the script about pull requests, all in one run: `{files, body, bot}`. */
function reviews(pullRequests, version = '10.0.0-rc.32') {
  const { status, stdout, stderr } = spawnSync(
    'bash',
    [SCRIPT, '--review', version],
    {
      encoding: 'utf8',
      input: pullRequests.map(pr => JSON.stringify(pr)).join('\n'),
    },
  );
  assert.equal(status, 0, stderr);
  const answers = stdout
    .trim()
    .split('\n')
    .map(line => JSON.parse(line));
  assert.equal(answers.length, pullRequests.length);
  return answers;
}

/** Changed files as GitHub answers them, from `path: changed lines`. */
const filesOf = changes =>
  Object.entries(changes).map(([filename, lines]) => ({
    filename,
    status: 'modified',
    additions: Math.ceil(lines / 2),
    deletions: Math.floor(lines / 2),
  }));

const COMPILER = 'compiler/compiler/src/main/kotlin/me/ahoo/wow/compiler/model';
const RUNTIME = 'core/runtime/src/main/kotlin/me/ahoo/wow/runtime';
const ENGINE = 'typescript/wow-view-engine/src';

// The level each change asks for. The rows with a number are merged pull
// requests, with the files that decided them.
const LEVELS = [
  // By its size, wherever the published main code is.
  ['100 lines', { [`${COMPILER}/ModelReport.kt`]: 100 }, 'none'],
  ['101 lines', { [`${COMPILER}/ModelReport.kt`]: 101 }, 'quick'],
  ['300 lines', { [`${COMPILER}/ModelReport.kt`]: 300 }, 'quick'],
  ['301 lines', { [`${COMPILER}/ModelReport.kt`]: 301 }, 'deep'],
  [
    '301 lines over three modules',
    {
      [`${COMPILER}/ModelReport.kt`]: 101,
      [`${ENGINE}/ui/DataWorkbench.tsx`]: 100,
      'platform/ops/console/src/pages/TopologyPage.tsx': 100,
    },
    'deep',
  ],
  // What nobody downloads, what a tool writes and what only tests.
  [
    'tests, stories, generated code and documents of any size',
    {
      'core/kernel/src/test/kotlin/me/ahoo/wow/kernel/KernelTest.kt': 900,
      'platform/ops/console/src/App.test.tsx': 900,
      'platform/ops/console/src/generated/index.ts': 900,
      'typescript/wow-view-store/src/generated/index.ts': 900,
      'typescript/storybook/stories/view-engine/Analysis.stories.tsx': 900,
      'examples/eshop/web/src/pages/ShopPage.tsx': 900,
      'test/test-dsl/src/main/kotlin/me/ahoo/wow/test/AggregateSpec.kt': 900,
      'documentation/docs/en/guide/http.md': 900,
      'documentation/designs/03-log-and-snapshot.md': 900,
      'backends/clickhouse/README.md': 900,
      'deploy/ops/README.md': 900,
      '.github/AGENTS.md': 900,
      '.github/PULL_REQUEST_TEMPLATE': 90,
      '.github/ISSUE_TEMPLATE/bug_report.yml': 90,
      'AGENTS.md': 900,
    },
    'none',
  ],
  [
    '#10322, tests of the runtime',
    {
      'core/runtime/src/test/kotlin/me/ahoo/wow/runtime/schedule/ManualRunDueSlotTickTest.kt': 13,
    },
    'none',
  ],
  [
    '#10250, a question of the board',
    {
      [`${ENGINE}/react/actionValue.ts`]: 28,
      [`${ENGINE}/react/useRecordActions.ts`]: 42,
    },
    'none',
  ],
  [
    '#10173, an example service',
    {
      'examples/eshop/basket/basket-server/src/main/kotlin/me/ahoo/wow/example/eshop/basket/server/BasketAuthorization.kt': 37,
      'edge/openapi/src/test/resources/openapi/eshop-catalog-service.json': 260,
    },
    'none',
  ],
  // What cannot be taken back, one line of it.
  [
    'a stored document',
    {
      'backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoLogDocuments.kt': 1,
    },
    'quick',
  ],
  [
    'a message format',
    {
      'core/spi/src/main/kotlin/me/ahoo/wow/spi/transport/EnvelopeCodec.kt': 1,
    },
    'quick',
  ],
  [
    'REST',
    { 'edge/http/src/main/kotlin/me/ahoo/wow/http/WowRoutes.kt': 1 },
    'quick',
  ],
  [
    'the contract of a service of the platform',
    { 'platform/view-store/view-store-server/manifest/baseline.json': 1 },
    'quick',
  ],
  [
    'a stored document that moves out of the listed directories',
    [
      {
        filename: `${COMPILER}/MongoLogDocuments.kt`,
        previous_filename:
          'backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoLogDocuments.kt',
        status: 'renamed',
        additions: 0,
        deletions: 0,
      },
    ],
    'quick',
  ],
  // What goes wrong unseen.
  [
    '#10319, the order of two steps',
    {
      [`${RUNTIME}/source/TopicSubscriptions.kt`]: 20,
      [`${RUNTIME}/health/NodeHealth.kt`]: 2,
    },
    'quick',
  ],
  [
    '#10130, a sensitive value of a join',
    {
      'platform/analytics/catalog/domain/src/main/kotlin/me/ahoo/wow/analytics/catalog/domain/dataset/DatasetBinder.kt': 4,
    },
    'quick',
  ],
  [
    'who is asking',
    {
      'host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/security/IdentityRelaying.kt': 1,
    },
    'quick',
  ],
  [
    'how a condition is compiled',
    { [`${ENGINE}/filter/compile.ts`]: 1 },
    'quick',
  ],
  // CI, build, deployment and rulers.
  [
    '#10358, a workflow that publishes',
    { '.github/workflows/package-deploy.yml': 2 },
    'deep',
  ],
  ['a workflow with a secret', { '.github/workflows/renovate.yml': 1 }, 'deep'],
  ['another workflow', { '.github/workflows/soak.yml': 40 }, 'quick'],
  ['#10100, a deployment', { 'deploy/ops/values.yaml': 7 }, 'quick'],
  ['#10320, a build file', { 'core/runtime/build.gradle.kts': 24 }, 'quick'],
  ['a ceiling on file sizes', { '.github/file-size-ratchet.json': 2 }, 'quick'],
  ['a coverage exclusion', { 'codecov.yml': 2 }, 'quick'],
  [
    '#10324, the exceptions',
    { 'documentation/designs/exceptions.md': 4 },
    'quick',
  ],
  [
    'a check, and its tests',
    { '.github/scripts/repo-hygiene.test.mjs': 4 },
    'quick',
  ],
];

test('the level a change asks for, by its lines and its paths', () => {
  const answers = reviews(
    LEVELS.map(([, changes]) => ({
      files: Array.isArray(changes) ? changes : filesOf(changes),
      body: '',
    })),
  );
  assert.deepEqual(
    LEVELS.map(([name], i) => `${name}: ${answers[i].level}`),
    LEVELS.map(([name, , level]) => `${name}: ${level}`),
  );
  // Without a review line, only what asks for none passes.
  for (const { level, verdict } of answers)
    assert.equal(verdict, level === 'none' ? 'pass' : 'refused');
});

test('the SPI, the published API and the configuration keys count from 10.0.0 on', () => {
  // The API report is Markdown, and yet no document.
  const later = [
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/config/WowConfiguration.kt',
    'compiler/gradle-plugin/api/gradle-plugin.api',
    'typescript/wow-react/test/api/index.api.md',
    'extensions/cosid/src/main/resources/META-INF/spring-configuration-metadata.json',
    'host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/http/HttpProperties.kt',
  ].map(path => ({ files: filesOf({ [path]: 1 }) }));
  const levels = version => reviews(later, version).map(({ level }) => level);
  assert.deepEqual(new Set(levels('10.0.0-rc.32')), new Set(['none']));
  for (const version of ['10.0.0', '10.0.1', '10.1.0-alpha.1', '11.0.0-rc.1'])
    assert.deepEqual(new Set(levels(version)), new Set(['quick']), version);
});

const QUICK = { [`${RUNTIME}/source/TopicSubscriptions.kt`]: 20 };
const DEEP = { '.github/workflows/package-deploy.yml': 2 };
const NONE = { 'documentation/docs/en/guide/http.md': 9 };

// The template as an author finds it, with the line filled in or not.
const template = line =>
  read('.github/PULL_REQUEST_TEMPLATE').replace(/^Review:$/m, line);

const LINES = [
  // What the change asks for, or more.
  [QUICK, 'Review: quick eccdb011dc 0', 'pass'],
  [QUICK, 'Review: deep eccdb011dc 2', 'pass'],
  [DEEP, 'Review: deep eccdb011dc 2', 'pass'],
  [
    DEEP,
    'Review: deep a0920c5140f1f1f0b2a3c4d5e6f708192a3b4c5d 0, all fixed',
    'pass',
  ],
  // As people and tools write it.
  [QUICK, '## Goal\r\n\r\nx\r\n\r\nReview: quick eccdb011dc 0\r\n', 'pass'],
  [QUICK, '- **Review:** `quick` `eccdb011dc` 0', 'pass'],
  [QUICK, 'review: Quick eccdb01 0', 'pass'],
  [QUICK, template('Review: quick eccdb011dc 0'), 'pass'],
  // The line of the first reading stays above that of the second.
  [QUICK, 'Review: quick eccdb011dc 1\nReview: deep a0920c5140 0', 'pass'],
  // Nothing is asked for: no line, an empty one or any other.
  [NONE, null, 'pass'],
  [NONE, template('Review:'), 'pass'],
  [NONE, 'Review: none the words of a page', 'pass'],
  [NONE, 'Review: quick eccdb011dc 1', 'pass'],
  // Nothing is said.
  [QUICK, null, 'refused'],
  [QUICK, '', 'refused'],
  [QUICK, template('Review:'), 'refused'],
  [QUICK, '<!-- Review: quick eccdb011dc 0 -->', 'refused'],
  [QUICK, 'x <!--\nReview: quick eccdb011dc 0', 'refused'],
  [QUICK, 'The Review: quick eccdb011dc 0 stands elsewhere', 'refused'],
  // Something is missing from it.
  [QUICK, 'Review: quick', 'refused'],
  [QUICK, 'Review: quick eccdb011dc', 'refused'],
  [QUICK, 'Review: quick <commit> 0', 'refused'],
  [QUICK, 'Review: quick main 0', 'refused'],
  [DEEP, 'Review: deep 0', 'refused'],
  // Less than the change asks for.
  [DEEP, 'Review: quick eccdb011dc 0', 'refused'],
  [DEEP, 'Review: none two words of a comment', 'refused'],
  [QUICK, 'Review: none a small fix', 'refused'],
  [QUICK, 'Review: none', 'refused'],
  [QUICK, 'Review: none <why>', 'refused'],
  // #10358: "a finding of medium or above makes it a deep one".
  [QUICK, 'Review: quick eccdb011dc 5', 'refused'],
  // Only a pure move, a rename or comments lowers it, and must say "only".
  [DEEP, 'Review: none only a move', 'lowered'],
  [DEEP, 'Review: none only a pure move: ManifestTree in two', 'lowered'],
  [QUICK, 'Review: none a pure rename', 'lowered'],
  [QUICK, 'Review: none, comments only', 'lowered'],
  [QUICK, 'Review: none only comments and KDoc', 'lowered'],
  [DEEP, 'Review: quick eccdb011dc 0 only a move', 'lowered'],
  [QUICK, 'Review: none only 20 lines, most of them a move', 'refused'],
  [QUICK, 'Review: none moves the check behind the commit', 'refused'],
  [QUICK, 'Review: none only a small fix; see the comments', 'refused'],
];

test('what a body says of its review, against what the change asks for', () => {
  const answers = reviews(
    LINES.map(([changes, body]) => ({ files: filesOf(changes), body })),
  );
  assert.deepEqual(
    LINES.map(([, body], i) => `${body}: ${answers[i].verdict}`),
    LINES.map(([, body, verdict]) => `${body}: ${verdict}`),
  );
  // Only what passes says nothing.
  for (const { verdict, message } of answers)
    assert.equal(message === '', verdict === 'pass');
});

test('a refusal names the level, the files that ask for it and the line to write', () => {
  const many = Object.fromEntries(
    Array.from({ length: 7 }, (_, i) => [`${COMPILER}/File${i}.kt`, 50 + i]),
  );
  const [deep, found, less, lowered] = reviews([
    { files: filesOf(many), body: '' },
    { files: filesOf(QUICK), body: 'Review: quick eccdb011dc 5' },
    { files: filesOf(DEEP), body: 'Review: quick eccdb011dc 0' },
    { files: filesOf(DEEP), body: 'Review: none only comments' },
  ]).map(({ message }) => message);
  assert.match(deep, /^This change asks for a deep review/);
  assert.match(deep, /\n- 371 changed lines of published main code/);
  // The largest first, and the rest as a number.
  assert.match(deep, /File6\.kt, .*File2\.kt and 2 more\n/);
  assert.match(deep, /\nIts body has no review line\.\n/);
  assert.match(deep, /\nReview: deep <commit that was read> <number of /);
  assert.match(deep, /\nReview: none only a move$/);
  assert.match(found, /asks for a quick review/);
  assert.match(found, /TopicSubscriptions\.kt/);
  assert.match(found, /becomes a deep one\.\n/);
  assert.match(found, /\nReview: deep <commit/);
  assert.match(less, /says "Review: quick eccdb011dc 0", which is less\.\n/);
  assert.match(less, /- a workflow that publishes or holds a secret: /);
  assert.match(lowered, /the patrol reads each/);
  assert.match(lowered, /package-deploy\.yml$/);
});

test('a dependency bot is exempt for what it updates, not for main code', () => {
  const updates = {
    'gradle/libs.versions.toml': 40,
    'pnpm-lock.yaml': 900,
    '.github/workflows/package-deploy.yml': 4,
    'deploy/helm/wow-service/values.yaml': 2,
  };
  const [bot, person, botWithCode] = reviews([
    { files: filesOf(updates), body: 'x', bot: true },
    { files: filesOf(updates), body: 'x', bot: false },
    { files: filesOf({ ...updates, ...QUICK }), body: 'x', bot: true },
  ]);
  assert.deepEqual([bot.level, bot.verdict], ['none', 'pass']);
  assert.deepEqual([person.level, person.verdict], ['deep', 'refused']);
  assert.deepEqual(
    [botWithCode.level, botWithCode.verdict],
    ['quick', 'refused'],
  );
});

// ---- The whole script, with a `gh` that answers from files ----

const FAKE_GH = `#!/usr/bin/env bash
set -euo pipefail
cd "$PULL_REQUEST"
printf '%q ' "$@" >>calls; echo >>calls
filter=.
expression() { jq --arg at "$1" '.[$at] | if . == null then null else {byteSize: .} end' sizes.json; }
case "$*" in
  'api graphql '*)
    shift 2
    while (( $# > 0 )); do
      case "$2" in
        before=*) before=$(expression "\${2#before=}") ;;
        base=*) base=$(expression "\${2#base=}") ;;
        head=*) head=$(expression "\${2#head=}") ;;
      esac
      shift 2
    done
    jq -n --argjson before "$before" --argjson base "$base" --argjson head "$head" \\
      '{data: {repository: {before: $before, base: $base, head: $head}}}'
    ;;
  *'/files?per_page=100') cat files.json ;;
  *'/git/trees/'*) jq -n '{truncated: false, tree: [range(1000) | {type: "blob"}]}' ;;
  'api repos/o/r/compare/main...head?per_page=1 --jq '*)
    [[ ! -e compare-fails ]] || { echo 'HTTP 502' >&2; exit 1; }
    jq "\${@: -1}" <<<'{"base_commit":{"sha":"tip"},"merge_base_commit":{"sha":"fork"}}'
    ;;
  'api repos/o/r/pulls/7') cat pull.json ;;
  *) echo "gh $*: not expected" >&2; exit 1 ;;
esac
`;

const BIN = mkdtempSync(join(tmpdir(), 'pr-safety-bin-'));
after(() => rmSync(BIN, { recursive: true, force: true }));
writeFileSync(join(BIN, 'gh'), FAKE_GH);
chmodSync(join(BIN, 'gh'), 0o755);

/** Runs the script as the workflow does, on a pull request GitHub answers. */
function prSafety({
  files,
  body = '',
  headRef = 'fix/x',
  fork = false,
  ...rest
}) {
  const dir = mkdtempSync(join(tmpdir(), 'pr-safety-'));
  try {
    writeFileSync(join(dir, 'files.json'), JSON.stringify([files]));
    writeFileSync(join(dir, 'sizes.json'), JSON.stringify(rest.sizes ?? {}));
    if (rest.compareFails) writeFileSync(join(dir, 'compare-fails'), '');
    writeFileSync(
      join(dir, 'pull.json'),
      JSON.stringify({
        state: 'open',
        changed_files: files.length,
        labels: [],
        body,
        base: { ref: 'main', sha: 'basesha', repo: { full_name: 'o/r' } },
        head: {
          ref: headRef,
          sha: 'head',
          repo: { full_name: fork ? 'someone/r' : 'o/r' },
        },
      }),
    );
    const { status, stdout, stderr } = spawnSync('bash', [SCRIPT], {
      cwd: dir,
      encoding: 'utf8',
      env: {
        ...process.env,
        PATH: `${BIN}:${process.env.PATH}`,
        PULL_REQUEST: dir,
        GH_REPO: 'o/r',
        PR_NUMBER: '7',
      },
    });
    return {
      status,
      stdout,
      stderr,
      left: readdirSync(dir).sort(),
      calls: readFileSync(join(dir, 'calls'), 'utf8'),
    };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('PR Safety passes, warns and refuses by the review line', () => {
  const passed = prSafety({
    files: filesOf(QUICK),
    body: 'Review: quick eccdb011dc 0',
  });
  assert.equal(passed.status, 0, passed.stderr);
  assert.doesNotMatch(passed.stdout, /^::/m);
  // A change to no rule file asks GitHub for nothing more.
  assert.equal(passed.calls.trim().split('\n').length, 3, passed.calls);

  const lowered = prSafety({
    files: filesOf(QUICK),
    body: 'Review: none only a move',
  });
  assert.equal(lowered.status, 0, lowered.stderr);
  assert.match(lowered.stdout, /^::warning title=PR Safety: review::/m);

  const refused = prSafety({ files: filesOf(QUICK), body: 'Review:' });
  assert.equal(refused.status, 1);
  assert.match(
    refused.stdout,
    /^::error title=PR Safety: review::This change/m,
  );
});

test("the exemption is for a bot's branch of this repository, not for a fork's of that name", () => {
  const update = { files: filesOf({ 'gradle/libs.versions.toml': 2 }) };
  for (const [headRef, fork, status] of [
    ['renovate/spring', false, 0],
    ['dependabot/npm_and_yarn/ws-8.19.0', false, 0],
    ['renovate/spring', true, 1],
    ['fix/renovate/spring', false, 1],
  ])
    assert.equal(
      prSafety({ ...update, headRef, fork }).status,
      status,
      `${headRef}, fork: ${fork}`,
    );
});

test('a path or a body with commands in it runs none, for the shell or for the runner', () => {
  const evil = '$(touch owned)`touch owned`";touch owned;\'';
  const { status, stdout, left } = prSafety({
    files: [
      ...filesOf({
        [`core/runtime/src/main/${evil}\n::add-mask::a\r::stop-commands::x%0A::error::y.kt`]: 5,
      }),
      {
        filename: `${evil}/AGENTS.md`,
        status: 'added',
        additions: 1,
        deletions: 0,
      },
    ],
    body: `Review: none ${evil} %0A::error::z \u0000\n::add-mask::b`,
    sizes: { [`head:${evil}/AGENTS.md`]: 9000 },
  });
  assert.equal(status, 1);
  assert.deepEqual(left, ['calls', 'files.json', 'pull.json', 'sizes.json']);
  // Each line that starts a command is one of ours, and none decodes to one.
  const commands = stdout.split(/[\r\n]/).filter(line => /^\s*::/.test(line));
  assert.equal(commands.length, 2, stdout);
  for (const command of commands) {
    assert.match(command, /^::error title=PR Safety: (size|review)::/);
    assert.doesNotMatch(command, /%0[AD]::/);
  }
  assert.ok(commands.some(command => command.includes(evil)));
  // A message is one line: two of the log, and the two errors.
  assert.equal(stdout.trimEnd().split('\n').length, 4, stdout);
});

test('a rule file or a design page over its limit may not grow, and none may grow over it', () => {
  const page = name => `documentation/designs/${name}.md`;
  // [path, at the merge base, on main now, in the pull request, refused].
  const rows = [
    // Under its limit, up to the last byte.
    ['AGENTS.md', 16245, 16245, 16384, false],
    ['CONTRIBUTING.md', 16314, 16314, 16385, true],
    ['RELEASING.md', 13846, 13846, 16000, false],
    // Two pull requests that each fit alone.
    ['typescript/wow-react/AGENTS.md', 3588, 8000, 4000, true],
    // Over it already: shrinks, stays, grows by one byte.
    ['typescript/RELEASING.md', 54340, 54340, 54000, false],
    ['typescript/AGENTS.md', 12790, 12790, 12790, false],
    [page('01-programming-model'), 24456, 24456, 24457, true],
    // It grew on main alone.
    [page('04-subscriptions'), 23435, 23500, 23435, false],
    // main cut it down meanwhile, and there is room again.
    [page('08-data-protocols'), 24265, 15000, 24300, false],
    // New ones, one of them too long from the start.
    [page('10-security'), null, null, 20480, false],
    [page('11-datasets-and-platform'), null, null, 20481, true],
    ['deploy/AGENTS.md', null, null, 8193, true],
    [page('constitution'), 3659, 3659, 6145, true],
    [page('exceptions'), 2317, 2317, 4096, false],
    [page('principles'), 25799, 25799, 26700, true],
    // No limit: a dated note, a page of the site, and the file a test extends.
    [page('2026-12-15-dataset-insights-design'), 45358, 45358, 50000, false],
    ['documentation/docs/en/guide/http.md', 90000, 90000, 99000, false],
    ['typescript/wow-view-engine/AGENTS.md', 221952, 221952, 222400, false],
  ];
  const sizes = {};
  for (const [path, before, base, head] of rows) {
    if (before !== null) sizes[`fork:${path}`] = before;
    if (base !== null) sizes[`tip:${path}`] = base;
    sizes[`head:${path}`] = head;
  }
  const { status, stdout, stderr } = prSafety({
    files: rows.map(([filename, before]) => ({
      filename,
      status: before === null ? 'added' : 'modified',
      additions: 1,
      deletions: 0,
    })),
    body: 'Review: quick eccdb011dc 0',
    sizes,
  });
  const errors = stdout.match(/^::error title=PR Safety: size::.*$/gm);
  assert.deepEqual(
    errors.map(line => /size::(\S+) may have/.exec(line)[1]),
    rows.filter(row => row[4]).map(([path]) => path),
    stderr,
  );
  assert.equal(status, 1);
  assert.match(
    errors[0],
    /CONTRIBUTING\.md may have 16384 bytes, and this pull request takes it from 16314 to 16385\. Take at least 1 out of it/,
  );
});

test('a renamed or deleted rule file', () => {
  const designs = 'documentation/designs';
  const renamed = (from, to) => ({
    filename: `${designs}/${to}`,
    previous_filename: `${designs}/${from}`,
    status: 'renamed',
    additions: 1,
    deletions: 1,
  });
  const run = (file, sizes) =>
    prSafety({
      files: [file],
      body: 'Review: quick eccdb011dc 0',
      sizes: Object.fromEntries(
        Object.entries(sizes).map(([at, bytes]) => {
          const [commit, name] = at.split(':');
          return [`${commit}:${designs}/${name}`, bytes];
        }),
      ),
    }).status;
  // A page keeps its past under a new name.
  const page = renamed('04-subscriptions.md', '04-handlers.md');
  const was = {
    'fork:04-subscriptions.md': 23435,
    'tip:04-subscriptions.md': 23435,
  };
  assert.equal(run(page, { ...was, 'head:04-handlers.md': 23000 }), 0);
  assert.equal(run(page, { ...was, 'head:04-handlers.md': 23436 }), 1);
  // A note without a limit that becomes a page starts under the page's.
  const note = renamed(
    '2026-10-26-security-review-design.md',
    '10-security.md',
  );
  const noted = { 'fork:2026-10-26-security-review-design.md': 25000 };
  assert.equal(run(note, { ...noted, 'head:10-security.md': 24000 }), 1);
  assert.equal(run(note, { ...noted, 'head:10-security.md': 20000 }), 0);
  // A deleted page has no size, and needs none.
  const gone = {
    filename: `${designs}/09-capability-parity.md`,
    status: 'removed',
    additions: 0,
    deletions: 9,
  };
  assert.equal(run(gone, {}), 0);
});

test('an answer that does not come refuses the pull request', () => {
  const files = filesOf({ 'AGENTS.md': 2 });
  const sizes = { 'fork:AGENTS.md': 100, 'tip:AGENTS.md': 100 };
  assert.equal(
    prSafety({ files, sizes: { ...sizes, 'head:AGENTS.md': 120 } }).status,
    0,
  );
  const unknown = prSafety({ files, sizes });
  assert.equal(unknown.status, 1);
  assert.match(unknown.stdout, /GitHub gave no size for AGENTS\.md/);
  assert.notEqual(
    prSafety({
      files,
      sizes: { ...sizes, 'head:AGENTS.md': 120 },
      compareFails: true,
    }).status,
    0,
  );
});
