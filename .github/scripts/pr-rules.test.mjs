/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import {
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import {
  frozenSampleErrors,
  limitOf,
  LOWERED,
  PATHS,
  review,
  sizeErrors,
} from './pr-rules.mjs';
import { readProjectVersion, ROOT } from './project-version.mjs';
import { trackedFiles } from './repo-hygiene.mjs';
import { permissionsOf, workflowJobs } from './test-support/workflow-jobs.mjs';

const read = file => readFileSync(join(ROOT, file), 'utf8');
const TRACKED = trackedFiles();
const RC = '10.0.0-rc.32';

/** Changed files as GitHub answers them, from `path: changed lines`. */
const filesOf = changes =>
  Object.entries(changes).map(([filename, lines]) => ({
    filename,
    additions: Math.ceil(lines / 2),
    deletions: Math.floor(lines / 2),
  }));
const levelOf = (changes, version = RC) =>
  review({ files: filesOf(changes) }, version).level;

// ---- Which review a change asks for ----

const COMPILER = 'compiler/compiler/src/main/kotlin/me/ahoo/wow/compiler/model';
const DSL = 'test/test-dsl/src/main/kotlin/me/ahoo/wow/test';

test('the changed lines of published main code ask for a level, all together', () => {
  for (const [lines, level] of [
    [100, 'none'],
    [101, 'quick'],
    [300, 'quick'],
    [301, 'deep'],
  ])
    assert.equal(levelOf({ [`${COMPILER}/ModelReport.kt`]: lines }), level);
  assert.equal(
    levelOf({
      [`${COMPILER}/ModelReport.kt`]: 101,
      [`${DSL}/AggregateSpec.kt`]: 100,
      'platform/ops/console/src/pages/TopologyPage.tsx': 100,
    }),
    'deep',
  );
});

test('some paths ask for a level by themselves, and some for none at any size', () => {
  const levels = {
    deep: ['.github/workflows/package-deploy.yml'],
    quick: [
      // What cannot be taken back.
      'api/api/src/main/kotlin/me/ahoo/wow/api/naming/TypeNames.kt',
      'backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoLogDocuments.kt',
      'core/spi/src/main/kotlin/me/ahoo/wow/spi/transport/EnvelopeCodec.kt',
      'edge/http/src/main/kotlin/me/ahoo/wow/http/WowRoutes.kt',
      'extensions/models/src/main/kotlin/me/ahoo/wow/models/tree/Leaf.kt',
      'migration/migrate-data/src/main/kotlin/me/ahoo/wow/migrate/MigrationMap.kt',
      'platform/view-store/view-store-domain/src/main/kotlin/me/ahoo/wow/viewstore/domain/ScopedIds.kt',
      `${COMPILER}/route/ServiceRouteResolver.kt`,
      // What goes wrong unseen.
      'api/api/src/main/kotlin/me/ahoo/wow/api/annotation/Access.kt',
      'core/runtime/src/main/kotlin/me/ahoo/wow/runtime/source/TopicSubscriptions.kt',
      'host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/security/IdentityRelaying.kt',
      'platform/ops/ops-server/src/main/kotlin/me/ahoo/wow/ops/server/OpsAuthorizer.kt',
      'typescript/wow-ai-tools/src/core/maskConditions.ts',
      'typescript/wow-ai-tools/src/core/redact.ts',
      'typescript/wow-ai-tools/src/view/withheldToken.ts',
      'typescript/wow-view-engine/src/filter/compile.ts',
      'typescript/wow-view-engine/src/record/compile.ts',
      `${COMPILER}/aggregate/AccessResolver.kt`,
      // CI, build, deployment and rulers.
      '.github/file-size-ratchet.json',
      '.github/scripts/repo-hygiene.test.mjs',
      '.github/workflows/soak.yml',
      'codecov.yml',
      'core/runtime/build.gradle.kts',
      'deploy/ops/values.yaml',
      'documentation/designs/exceptions.md',
      'documentation/designs/constitution.md',
      'documentation/designs/principles.md',
      'platform/ops/ops-server/Dockerfile',
      'typescript/wow-client/vitest.config.ts',
    ],
    none: [
      '.github/AGENTS.md',
      '.github/PULL_REQUEST_TEMPLATE',
      'backends/clickhouse/README.md',
      'compiler/gradle-plugin/src/test/kotlin/me/ahoo/wow/gradle/DockerfileFunctionalTest.kt',
      'core/kernel/src/test/kotlin/me/ahoo/wow/kernel/KernelTest.kt',
      'examples/eshop/web/src/pages/ShopPage.tsx',
      'platform/ops/console/src/app/App.test.tsx',
      'test/simulation/src/main/kotlin/me/ahoo/wow/simulation/BlockLog.kt',
      'typescript/wow-view-store/src/generated/index.ts',
      // What `pnpm set-version` writes.
      'deploy/helm/wow-service/Chart.yaml',
      'gradle.properties',
      'typescript/wow-client/package.json',
    ],
  };
  for (const [level, paths] of Object.entries(levels))
    for (const path of paths) {
      assert.equal(
        levelOf({ [path]: level === 'none' ? 900 : 1 }),
        level,
        path,
      );
      assert.ok(TRACKED.includes(path), `${path} is gone`);
    }
});

test('a file that leaves a listed directory is asked for by its old name', () => {
  const [file] = filesOf({ [`${COMPILER}/MongoLogDocuments.kt`]: 0 });
  const previous_filename =
    'backends/mongo/src/main/kotlin/MongoLogDocuments.kt';
  const files = [{ ...file, previous_filename }];
  assert.equal(review({ files }, RC).level, 'quick');
});

test('what is published and the configuration keys count from 10.0.0 on', () => {
  for (const path of [
    'compiler/gradle-plugin/api/gradle-plugin.api',
    'extensions/cosid/src/main/resources/META-INF/spring-configuration-metadata.json',
    // Markdown, and yet no document.
    'typescript/wow-react/test/api/index.api.md',
  ]) {
    assert.equal(levelOf({ [path]: 1 }), 'none');
    for (const version of ['10.0.0', '10.1.0-alpha.1', '11.0.0-rc.1'])
      assert.equal(levelOf({ [path]: 1 }, version), 'quick', path);
  }
});

test('a dependency bot is exempt for what it updates, not for code or a limit', () => {
  const updates = {
    'gradle/libs.versions.toml': 40,
    '.github/workflows/package-deploy.yml': 4,
    '.github/scripts/run-unpinned.sh': 2,
  };
  const bot = changes => review({ files: filesOf(changes), bot: true }, RC);
  assert.equal(levelOf(updates), 'deep');
  assert.equal(bot(updates).level, 'none');
  for (const path of [
    'core/spi/src/main/A.kt',
    '.github/scripts/ci-scope.mjs',
    '.github/file-size-ratchet.json',
    'codecov.yml',
  ])
    assert.equal(bot({ ...updates, [path]: 1 }).level, 'quick', path);
});

// ---- The lists ----

/** The patterns one with `(a|b)` stands for, each without a choice in it. */
function choices(pattern) {
  const group = /\((?!\?)([^()]*)\)/.exec(pattern);
  return group === null
    ? pattern.split('|')
    : group[1]
        .split('|')
        .flatMap(choice => choices(pattern.replace(group[0], () => choice)));
}

test('each path of a list, and each choice in it, still names a file', () => {
  // A directory that moves would otherwise leave its list without a word.
  const patterns = Object.values(PATHS).flat();
  const all = patterns.flatMap(({ source, flags }) =>
    choices(source).map(choice => new RegExp(choice, flags)),
  );
  assert.ok(all.length > patterns.length);
  for (const choice of all)
    assert.ok(
      TRACKED.some(file => choice.test(file)),
      `${choice}`,
    );
});

test('published main code is what AGENTS.md calls so', () => {
  const [, row] = /^\| Published main code: ([^;]+);/m.exec(read('AGENTS.md'));
  const named = [...row.matchAll(/`([^`]+)`/g)].map(
    ([, name]) => new RegExp(`^${name.replace('*', '[^/]*')}/`),
  );
  const sources = TRACKED.filter(
    file =>
      /\/src\/main\/kotlin\/|^typescript\/[^/]+\/src\//.test(file) &&
      !file.includes('/generated/'),
  );
  assert.ok(sources.length > 1000);
  for (const file of sources)
    assert.equal(
      review({ files: filesOf({ [file]: 1 }) }, RC).lines > 0,
      named.some(name => name.test(file)),
      file,
    );
});

test('the workflows that publish or hold a secret are the listed ones', () => {
  const publishes = ([name, { body }]) =>
    /secrets(?:\.(?!GITHUB_TOKEN\b)|:)/.test(body) ||
    // The coverage job's id-token reaches Codecov alone.
    (name !== 'coverage' &&
      /(packages|pages|id-token): *write|write-all/.test(
        permissionsOf(body, 4) ?? '',
      ));
  for (const file of readdirSync(join(ROOT, '.github/workflows')))
    assert.equal(
      levelOf({ [`.github/workflows/${file}`]: 1 }) === 'deep',
      Object.entries(workflowJobs(file)).some(publishes),
      file,
    );
});

// ---- The review line ----

const SPI = { 'core/spi/src/main/kotlin/A.kt': 20 };
const RELEASE = { '.github/workflows/package-deploy.yml': 2 };
const judge = (changes, body) => review({ files: filesOf(changes), body }, RC);
const REPORT = 'https://github.com/Ahoo-Wang/Wow/pull/1#issuecomment-2';

test('what a body says of its review, against what the change asks for', () => {
  const template = read('.github/PULL_REQUEST_TEMPLATE');
  const filled = template.replace(/^Review:$/m, 'Review: quick eccdb011dc 0');
  for (const [changes, body, verdict] of [
    [SPI, 'Review: quick eccdb011dc 0', 'pass'],
    // A deep one says where its report is, at 0 findings too; a quick one need not.
    [SPI, 'Review: deep eccdb011dc 0', 'refused'],
    [SPI, `Review: deep eccdb011dc 0 ${REPORT}`, 'pass'],
    [RELEASE, 'Review: deep eccdb011dc 0', 'refused'],
    [RELEASE, 'Review: deep eccdb011dc 0, report below', 'pass'],
    [SPI, `Review: deep eccdb011dc 2 ${REPORT}`, 'pass'],
    [RELEASE, `Review: deep eccdb011dc 2, all fixed: ${REPORT}`, 'pass'],
    // What was found is kept, whatever the change asked for.
    [SPI, 'Review: deep eccdb011dc 2', 'refused'],
    [{ 'README.md': 9 }, 'Review: deep eccdb011dc 2, all fixed', 'refused'],
    [{ 'README.md': 9 }, null, 'pass'],
    // As people and tools write it.
    [SPI, filled, 'pass'],
    [SPI, 'x\r\n\r\n- **Review:** `Quick` `eccdb011dc` 0\r\n', 'pass'],
    [SPI, '## Review: quick eccdb011dc 0', 'pass'],
    [SPI, '1. Review: quick eccdb011dc 0', 'pass'],
    [SPI, 'about `<!--`\nReview: quick eccdb011dc 0', 'pass'],
    // Nothing is said, or not enough.
    [SPI, null, 'refused'],
    [SPI, template, 'refused'],
    [SPI, '<!--\nReview: quick eccdb011dc 0\n-->', 'refused'],
    [SPI, 'The Review: quick eccdb011dc 0', 'refused'],
    [SPI, 'Review: quick eccdb011dc', 'refused'],
    [SPI, 'Review: quick main 0', 'refused'],
    [SPI, 'Review: none a small fix', 'refused'],
    [RELEASE, 'Review: quick eccdb011dc 0', 'refused'],
    // A finding makes the quick review a deep one.
    [SPI, 'Review: quick eccdb011dc 5', 'refused'],
    [SPI, 'Review: quick eccdb011dc 5\nReview: quick a0920c5140 0', 'refused'],
    [
      SPI,
      `Review: quick eccdb011dc 5 ${REPORT}\nReview: deep a0920c5140 0 below`,
      'pass',
    ],
    [
      SPI,
      'Review: quick eccdb011dc 5\nReview: deep a0920c5140 0 below',
      'refused',
    ],
    [SPI, 'Review: deep eccdb011dc 5 below\n\n1. x', 'pass'],
    // Whoever read a small change found something: it is no small one.
    [{ 'README.md': 9 }, `Review: quick eccdb011dc 5 ${REPORT}`, 'refused'],
    [
      SPI,
      `Review: quick eccdb011dc 5 ${REPORT}\nReview: none only a move`,
      'refused',
    ],
    // An example is no word of its own.
    [
      SPI,
      'Review: quick eccdb011dc 0\n```\nReview: quick eccdb011dc 5\n```',
      'pass',
    ],
    [SPI, '~~~text\r\nReview: quick eccdb011dc 0\r\n~~~', 'refused'],
    // One wording lowers a level.
    [RELEASE, 'Review: none only a move: ManifestTree in two', 'lowered'],
    [SPI, 'Review: none only comments.', 'lowered'],
    [SPI, 'Review: none only a move and a fix of the lease', 'refused'],
    [SPI, 'Review: none move the check, just 5 lines', 'refused'],
    [SPI, 'Review: none renames the stored field, only in JSON', 'refused'],
    [SPI, 'Review: none comment and code, only small', 'refused'],
  ]) {
    const { verdict: found, message } = judge(changes, body);
    assert.equal(found, verdict, `${body}`);
    assert.equal(message === '', verdict === 'pass');
  }
});

test('a refusal names the files and the lines to write, as the template and CONTRIBUTING.md do', () => {
  const files = Array.from({ length: 7 }, (_, i) => `${COMPILER}/F${i}.kt`);
  const large = Object.fromEntries(files.map(file => [file, 50]));
  assert.match(judge(large, '').message, /350 changed .*F4\.kt, and 2 more\n/);
  assert.match(
    judge(large, '').message,
    /\nReview: deep <commit> <findings of medium or above> <link to the report, or "below">\n/,
  );

  // Copied as they stand, they work.
  for (const findings of [0, 2])
    assert.match(
      judge(SPI, `Review: deep eccdb011dc ${findings}`).message,
      /\nReview: deep <commit> <findings of medium or above> <link>$/,
    );
  assert.equal(judge(SPI, `Review: deep eccdb011dc 2 ${REPORT}`).findings, 2);
  assert.equal(judge(SPI, 'Review: none only a move').findings, undefined);
  // A later line does not take back what an earlier one found.
  assert.equal(
    judge(SPI, 'Review: quick eccdb011dc 5\nReview: deep a0920c5140 0')
      .findings,
    5,
  );
  assert.match(
    judge(SPI, `Review: quick eccdb011dc 2 ${REPORT}`).message,
    /so a deep one follows/,
  );
  const { message } = judge(SPI, 'Review: quick eccdb011dc');
  assert.match(message, /Its body says "Review: quick eccdb011dc"\.\n/);
  const [quick, ...lowered] = message.match(/^Review: .*$/gm);
  const read_ = quick.replace(/<commit> <.*>$/, 'eccdb011dc 0');
  assert.equal(judge(SPI, read_).verdict, 'pass');
  assert.equal(lowered.length, 3);
  for (const line of lowered)
    assert.equal(judge(SPI, line).verdict, 'lowered', line);

  for (const page of ['CONTRIBUTING.md', '.github/PULL_REQUEST_TEMPLATE'])
    for (const words of [
      'deep <commit> <findings of medium or above>',
      ...LOWERED,
    ])
      assert.ok(read(page).includes(words), `${page}: ${words}`);
});

// ---- The size of a rule file ----

test('every rule file and design page has its limit', () => {
  assert.deepEqual(
    TRACKED.filter(file => /(^|\/)AGENTS\.md$/.test(file) && !limitOf(file)),
    [],
  );
  assert.equal(limitOf('CONTRIBUTING.md'), 16384);
  assert.equal(limitOf('.github/RULES.md'), 8192);
  const designs = 'documentation/designs';
  const rows = read(`${designs}/README.md`).matchAll(
    /^\| (\[.*?) \|.*\| .*?(\d+) KB/gm,
  );
  const pages = [...rows].flatMap(([, links, limit]) =>
    [...links.matchAll(/\((.*?)\)/g)].map(([, page]) => [page, Number(limit)]),
  );
  assert.ok(pages.length > 10);
  // A page the table does not name is one nobody is sent to.
  assert.deepEqual(
    pages.map(([page]) => `${designs}/${page}`).sort(),
    TRACKED.filter(
      file => file.startsWith(`${designs}/`) && !file.endsWith('/README.md'),
    ).sort(),
  );
  for (const [page, limit] of pages)
    assert.equal(limitOf(`${designs}/${page}`), limit * 1024, page);
  assert.equal(limitOf(`${designs}/README.md`), undefined);
});

test('no file grows over its limit, and one that is over it may stay or shrink', () => {
  const errors = (was, now, previous_filename) =>
    sizeErrors(
      [{ filename: 'AGENTS.md', previous_filename }],
      { [previous_filename ?? 'AGENTS.md']: was },
      { 'AGENTS.md': now },
    );
  assert.deepEqual(errors(100, 16384), []);
  assert.match(
    errors(16300, 16385)[0],
    /^AGENTS\.md may have 16384 .* 16300 to 16385\./,
  );
  assert.equal(errors(undefined, 16385).length, 1);
  assert.deepEqual(errors(20000, 20000), []);
  assert.deepEqual(errors(20000, 19000), []);
  assert.equal(errors(20000, 20001).length, 1);
  assert.deepEqual(errors(20000, 19000, 'OLD.md'), []);
  assert.deepEqual(errors(20000, undefined), []);
});

// ---- The whole check, with a `gh` that answers from files ----

const FAKE_GH = `#!/usr/bin/env bash
answer="$ANSWERS/\${*//\\//_}"
[[ $* != *...bad0bad* ]] || { echo "HTTP 404: gh $*" >&2; exit 1; }
[[ -e $answer ]] || { echo "HTTP 502: gh $*" >&2; exit 1; }
cat "$answer"
`;

/**
 * Runs pr-safety.sh as the workflow does; `pages` are GitHub's lists of files, `reads` those of the
 * pull request at an earlier commit.
 */
function prSafety({
  pages,
  body,
  ref = 'fix/x',
  sha = 'eccdb011dc',
  fork = false,
  sizes = {},
  reads = {},
  baseVersion,
}) {
  const dir = mkdtempSync(join(tmpdir(), 'pr-safety-'));
  const pull = 'api repos/o/r/pulls/7';
  const tree = bytes => ({
    truncated: false,
    tree: Object.entries(bytes).map(([path, size]) => ({
      path,
      size,
      type: 'blob',
    })),
  });
  const answers = {
    [pull]: {
      changed_files: pages.flat().length,
      labels: [],
      body,
      base: { ref: 'release/10.x', sha: 'base', repo: { full_name: 'o/r' } },
      head: { ref, sha, repo: { full_name: fork ? 'x/r' : 'o/r' } },
    },
    [`api --paginate --slurp ${pull.slice(4)}/files?per_page=100`]: pages,
    'api repos/o/r/git/trees/base?recursive=1': tree({ a: 1 }),
    ...Object.fromEntries(
      Object.entries(reads).map(([commit, files]) => [
        `api repos/o/r/compare/release%2F10.x...${commit}?per_page=1`,
        { files },
      ]),
    ),
    ...(baseVersion && {
      'api repos/o/r/contents/gradle.properties?ref=release%2F10.x': {
        content: Buffer.from(`version=${baseVersion}\n`).toString('base64'),
      },
    }),
    ...(sizes.fork && {
      [`api repos/o/r/compare/release%2F10.x...${sha}?per_page=1`]: {
        merge_base_commit: { sha: 'fork' },
      },
      'api repos/o/r/git/trees/fork?recursive=1': tree(sizes.fork),
      [`api repos/o/r/git/trees/${sha}?recursive=1`]: tree(sizes.head),
    }),
  };
  try {
    writeFileSync(join(dir, 'gh'), FAKE_GH, { mode: 0o755 });
    for (const [call, answer] of Object.entries(answers))
      writeFileSync(
        join(dir, call.replaceAll('/', '_')),
        JSON.stringify(answer),
      );
    const before = readdirSync(dir).length;
    const run = spawnSync(
      'bash',
      [join(ROOT, '.github/scripts/pr-safety.sh')],
      {
        cwd: dir,
        encoding: 'utf8',
        env: {
          ...process.env,
          PATH: `${dir}:${process.env.PATH}`,
          ANSWERS: dir,
          GH_REPO: 'o/r',
          PR_NUMBER: '7',
        },
      },
    );
    assert.equal(readdirSync(dir).length, before, 'it wrote a file');
    return { ...run, commands: run.stdout.match(/^\s*::.*$/gm) ?? [] };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('PR Safety reads every page of files, and runs nothing a path or a body says', () => {
  const evil =
    '$(touch owned)`touch owned`";touch owned;\'\n::add-mask::a\r::error::%0A::b';
  const pages = [
    filesOf({ 'README.md': 1 }),
    filesOf({ [`core/spi/src/main/${evil}`]: 1, 'typescript/AGENTS.md': 1 }),
  ];
  const sizes = {
    fork: { 'typescript/AGENTS.md': 9000 },
    head: { 'typescript/AGENTS.md': 9001 },
  };
  const refused = prSafety({ pages, sizes, body: `Review: none ${evil}` });
  assert.equal(refused.status, 1);
  assert.equal(refused.commands.length, 2, refused.stdout);
  assert.match(
    refused.commands[0],
    /^::error title=PR Safety::This change asks for a quick/,
  );
  assert.match(
    refused.commands[1],
    /^::error title=PR Safety::typescript\/AGENTS\.md may have 8192/,
  );
  assert.match(refused.commands[0], /::error::%250A::b/);

  // An answer that does not come lets nothing pass.
  const body = 'Review: quick eccdb011dc 0';
  const failed = prSafety({ pages, body });
  assert.equal(failed.status, 1);
  assert.match(failed.commands.join(), /^::error .*Re-run this check/);

  sizes.head['typescript/AGENTS.md'] = 9000;
  const lowered = { pages, sizes, body: 'Review: none only a move' };
  const passed = prSafety(lowered);
  assert.equal(passed.status, 0, passed.stderr);
  assert.equal(passed.commands.length, 1);
  assert.match(passed.commands[0], /^::warning title=PR Safety::/);
});

test("PR Safety knows a bot's branch, not a fork's of that name, and the version it is on", () => {
  const pages = [filesOf({ '.github/workflows/renovate.yml': 2 })];
  assert.equal(prSafety({ pages, ref: 'renovate/x' }).status, 0);
  assert.equal(prSafety({ pages, ref: 'renovate/x', fork: true }).status, 1);
  assert.equal(prSafety({ pages, ref: 'fix/renovate/x' }).status, 1);

  const api = [filesOf({ 'core/spi/api/spi.api': 1 })];
  const { status, stdout } = prSafety({
    pages: api,
    body: 'Review: none only a move',
  });
  const later = !readProjectVersion().startsWith('10.0.0-');
  assert.equal(status, 0);
  assert.equal(/^::warning title=PR Safety::/m.test(stdout), later);
});

test('PR Safety refuses what the body does not say of a limit, a break and what nobody read', () => {
  const change = (filename, ...patch) => ({
    ...filesOf({ [filename]: 2 })[0],
    patch: ['@@ -1 +1 @@', ...patch].join('\n'),
  });
  const sink = 'backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/Sink.kt';
  const limit = change(
    sink,
    '-val RECHECK = 15.minutes',
    '+val RECHECK = 1.hours',
  );
  const says = 'Limit: RECHECK 15 min -> 1 h; guards against x; Owner: #1';
  const review_ = 'Review: quick eccdb011dc 0';
  const run = (files, body, more) =>
    prSafety({ pages: [files], body, ...more });

  const silent = run([limit], review_);
  assert.equal(silent.status, 1);
  assert.match(
    silent.commands.join(),
    /^::error .*%0ALimit: RECHECK 15\.minutes -> <now>; guards <against what>; Owner: </,
  );
  assert.equal(run([limit], `${says}\n${review_}`).status, 0);
  assert.match(silent.commands.join(), /The durations stand in Sink\.kt\.$/);
  // Written by hand on a bot's branch, it is nobody's update.
  assert.equal(run([limit], '', { ref: 'renovate/x' }).status, 1);

  const dump = change('core/spi/api/spi.api', '-\tpublic fun gone ()V');
  assert.match(
    run([dump], '## Breaking\n\nNone.\n').commands.join(),
    /^::error .*- core\/spi\/api\/spi\.api: public fun gone \(\)V$/,
  );

  // What a test loses is told, and stops nobody.
  const spec = 'core/spi/src/test/kotlin/A.kt';
  const told = run([change(spec, '-  a.assert().isTrue()')], '');
  assert.equal(told.status, 0);
  assert.match(
    told.commands.join(),
    /^::notice .*- A\.kt: a\.assert\(\)\.isTrue\(\)$/,
  );

  // Pushed again after the review.
  const sha = '4da60260d9e68f5f7893a62d6fd71113c22c4519';
  const now = change(sink, '-a', '+c');
  const later = (then, body = review_, commit = 'eccdb011dc') =>
    run([now], body, { sha, reads: { [commit]: then } });
  assert.equal(later([now]).status, 0);
  const unread = later([change(sink, '-a', '+b')]);
  assert.equal(unread.status, 1);
  assert.match(
    unread.commands.join(),
    /^::error title=PR Safety::2 changed lines .* at eccdb011dc, .*%0ASince: 4da60260d9 </,
  );
  assert.equal(
    later([change(sink, '-a', '+b')], `${review_}\nSince: 4da60260d9 repairs 1`)
      .status,
    0,
  );
  // The base merged in after those words changes nothing they were said of.
  const says_ = `${review_}\nSince: bb61cef281 repairs 1`;
  const then = (at, body = says_) =>
    run([now], body, {
      sha,
      reads: { eccdb011dc: [change(sink, '-a', '+b')], bb61cef281: at },
    }).status;
  assert.equal(then([now]), 0);
  assert.equal(then([change(sink, '-a', '+d')]), 1);
  // Wherever the line of this head stands; and one that names no commit helps nobody.
  const here = `Since: ${sha.slice(0, 10)} repairs 2`;
  assert.equal(
    then(
      [change(sink, '-a', '+d')],
      `${review_}\n${here}\nSince: bb61cef281 repairs 1`,
    ),
    0,
  );
  assert.match(
    run([now], `${review_}\nSince: bad0bad repairs`, {
      sha,
      reads: { eccdb011dc: [change(sink, '-a', '+b')] },
    }).commands.join(),
    /^::error title=PR Safety::2 changed lines/,
  );
  // Only what somebody has to read is asked for, and all of it is.
  const page = change('documentation/docs/en/a.md', '+x');
  const flow = change('.github/workflows/soak.yml', '+x');
  for (const [file, status] of [
    [page, 0],
    [flow, 1],
  ])
    assert.equal(
      run([now, file], review_, { sha, reads: { eccdb011dc: [now] } }).status,
      status,
      file.filename,
    );
  assert.match(
    run([now], 'Review: quick bad0bad 0', { sha }).commands.join(),
    /names bad0bad, a commit GitHub does not know/,
  );
  // No answer lets nothing pass.
  assert.match(
    run([now], review_, { sha }).commands.join(),
    /^::error .*Re-run this check/,
  );
});

test('frozen/** samples (both frozen/<x.Y.0>/ and flat frozen/) cannot be changed, renamed or removed once locked', () => {
  const sample =
    'core/runtime/src/test/resources/frozen/10.0.0/runtime-wire.json';
  const renamedInside =
    'core/runtime/src/test/resources/frozen/10.0.0/other.json';
  const renamedOut = 'core/runtime/src/test/resources/other.json';
  const flatGolden = 'core/runtime/src/test/resources/frozen/runtime-wire.json';
  const flatOther = 'core/runtime/src/test/resources/frozen/other.json';
  const flatSub = 'core/runtime/src/test/resources/frozen/sub/shape.json';
  const flatPatchDir =
    'core/runtime/src/test/resources/frozen/10.0.1/shape.json';
  const nextSample =
    'core/runtime/src/test/resources/frozen/10.1.0/runtime-wire.json';
  const nextNested =
    'core/runtime/src/test/resources/frozen/10.1.0/sub/runtime-wire.json';
  const tsGolden =
    'typescript/wow-view-engine/test/fixtures/frozen/10.0.0/record-view.json';

  assert.ok(
    TRACKED.includes(tsGolden),
    `${tsGolden} is tracked under frozen/10.0.0/`,
  );

  const rows = [
    // Changed, renamed, removed under frozen/10.0.0/: allowed on 10.0.0-rc.32, refused on 10.0.0 & 10.1.0-alpha.1.
    [{ filename: sample, status: 'modified' }, '10.0.0-rc.32', 0],
    [{ filename: sample, status: 'modified' }, '10.0.0', 1],
    [{ filename: sample, status: 'modified' }, '10.0.1', 1],
    [{ filename: sample, status: 'modified' }, '10.1.0-alpha.1', 1],
    [{ filename: tsGolden, status: 'modified' }, '10.0.0-rc.32', 0],
    [{ filename: tsGolden, status: 'modified' }, '10.0.0', 1],
    [{ filename: tsGolden, status: 'removed' }, '10.1.0-alpha.1', 1],
    [
      { filename: renamedInside, previous_filename: sample, status: 'renamed' },
      '10.0.0-rc.32',
      0,
    ],
    [
      { filename: renamedInside, previous_filename: sample, status: 'renamed' },
      '10.0.0',
      1,
    ],
    [
      { filename: renamedOut, previous_filename: sample, status: 'renamed' },
      '10.1.0-alpha.1',
      1,
    ],
    [
      { filename: sample, previous_filename: renamedOut, status: 'renamed' },
      '10.0.0',
      0,
    ],
    [{ filename: sample, status: 'removed' }, '10.0.0-rc.32', 0],
    [{ filename: sample, status: 'removed' }, '10.0.0', 1],
    [{ filename: sample, status: 'removed' }, '10.1.0-alpha.1', 1],
    // A new file is always allowed, at any base version.
    [{ filename: sample, status: 'added' }, '10.0.0-rc.32', 0],
    [{ filename: sample, status: 'added' }, '10.0.0', 0],
    [{ filename: sample, status: 'added' }, '10.1.0-alpha.1', 0],
    [{ filename: flatGolden, status: 'added' }, '10.0.0', 0],
    [{ filename: flatGolden, status: 'copied' }, '10.0.0', 0],
    // Next minor's directory stays mutable during its pre-release, then locks at 10.1.0.
    [{ filename: nextSample, status: 'modified' }, '10.1.0-alpha.1', 0],
    [{ filename: nextSample, status: 'modified' }, '10.1.0', 1],
    [{ filename: nextNested, status: 'modified' }, '10.1.0-alpha.1', 0],
    [{ filename: nextNested, status: 'modified' }, '10.1.0', 1],
    // Flat golden files directly under frozen/ belong to the initial 10.0.0 freeze.
    [{ filename: flatGolden, status: 'modified' }, '10.0.0-rc.32', 0],
    [{ filename: flatGolden, status: 'modified' }, '10.0.0', 1],
    [{ filename: flatGolden, status: 'modified' }, '10.0.1', 1],
    [{ filename: flatGolden, status: 'modified' }, '10.1.0-alpha.1', 1],
    [{ filename: flatGolden, status: 'removed' }, '10.0.0-rc.32', 0],
    [{ filename: flatGolden, status: 'removed' }, '10.0.0', 1],
    [
      {
        filename: renamedOut,
        previous_filename: flatGolden,
        status: 'renamed',
      },
      '10.0.0',
      1,
    ],
    [
      { filename: flatOther, previous_filename: flatGolden, status: 'renamed' },
      '10.0.0',
      1,
    ],
    [
      { filename: sample, previous_filename: flatGolden, status: 'renamed' },
      '10.0.0',
      1,
    ],
    [
      {
        filename: nextSample,
        previous_filename: flatGolden,
        status: 'renamed',
      },
      '10.0.0',
      1,
    ],
    [
      {
        filename: flatGolden,
        previous_filename: renamedOut,
        status: 'renamed',
      },
      '10.0.0',
      0,
    ],
    // Non-minor subdirectories under frozen/ fail closed at 10.0.0.
    [{ filename: flatSub, status: 'modified' }, '10.0.0-rc.32', 0],
    [{ filename: flatSub, status: 'modified' }, '10.0.0', 1],
    [{ filename: flatPatchDir, status: 'modified' }, '10.0.0', 1],
    // Non-frozen lookalike paths are false-alarm controls and must never match.
    [{ filename: 'x/unfrozen/a.json', status: 'modified' }, '10.0.0', 0],
    [{ filename: 'x/frozen.json', status: 'modified' }, '10.0.0', 0],
    [
      {
        filename: '.github/scripts/docs-frozen-samples.mjs',
        status: 'modified',
      },
      '10.0.0',
      0,
    ],
  ];
  for (const [file, version, expected] of rows) {
    const errors = frozenSampleErrors([file], version);
    assert.equal(
      errors.length,
      expected,
      `${file.status} ${file.filename} @ ${version}: ${errors}`,
    );
  }

  // Every tracked file under any frozen/ directory is covered and is a test resource (false-alarm control).
  const allFrozen = TRACKED.filter(path => /(?:^|\/)frozen\//.test(path));
  const flatFrozen = allFrozen.filter(
    path => !/(?:^|\/)frozen\/\d+\.\d+\.0\//.test(path),
  );
  assert.ok(
    flatFrozen.length >= 13,
    `expected at least 13 flat frozen files, found ${flatFrozen.length}`,
  );
  assert.ok(
    flatFrozen.includes('edge/http/src/test/resources/frozen/http-routes.json'),
    'http-routes.json must be in the flat frozen inventory',
  );
  for (const path of allFrozen) {
    assert.match(
      path,
      /\/(?:src\/(?:test|\w+Test)\/resources|test\/fixtures)\/(?:.+\/)?frozen\//,
      `${path}: unexpected non-test path under frozen/`,
    );
    for (const file of [
      { filename: path, status: 'modified' },
      { filename: path, status: 'removed' },
      { filename: renamedOut, previous_filename: path, status: 'renamed' },
    ]) {
      assert.equal(
        frozenSampleErrors([file], '10.0.0-rc.32').length,
        0,
        `${file.status} ${path} @ 10.0.0-rc.32`,
      );
      assert.equal(
        frozenSampleErrors([file], '99.0.0').length,
        1,
        `${file.status} ${path} @ 99.0.0`,
      );
    }
  }

  // Wired into pr-safety.sh -> pr-rules.mjs main(), reading live base.ref gradle.properties and failing closed.
  for (const [target, expectedPattern] of [
    [
      sample,
      /^::error title=PR Safety::core\/runtime\/src\/test\/resources\/frozen\/10\.0\.0\/runtime-wire\.json: frozen sample under frozen\/10\.0\.0\//,
    ],
    [
      flatGolden,
      /^::error title=PR Safety::core\/runtime\/src\/test\/resources\/frozen\/runtime-wire\.json: frozen sample under frozen\//,
    ],
  ]) {
    const touched = {
      ...filesOf({ [target]: 2 })[0],
      status: 'modified',
    };
    assert.equal(
      prSafety({ pages: [[touched]], body: '', baseVersion: '10.0.0-rc.32' })
        .status,
      0,
      target,
    );
    const refused = prSafety({
      pages: [[touched]],
      body: '',
      baseVersion: '10.0.0',
    });
    assert.equal(refused.status, 1, target);
    assert.match(refused.commands.join(), expectedPattern, target);
    const missing = prSafety({ pages: [[touched]], body: '' });
    assert.equal(missing.status, 1, target);
    assert.match(missing.commands.join(), /^::error .*Re-run this check/);
  }
});
