/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import {
  changedDurations,
  changedKeys,
  droppedAssertions,
  saidSince,
  unexplainedBreaks,
  unreadLines,
  unsaidLimits,
} from './pr-guards.mjs';
import { ROOT } from './project-version.mjs';

const file = (filename, ...patch) => ({
  filename,
  patch: ['@@ -1,3 +1,3 @@', ...patch].join('\n'),
});
const SINK =
  'backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/sink/ClickHouseSink.kt';
const OPTIONS = SINK.replace('Sink.kt', 'SinkOptions.kt');
const PAGE = 'documentation/docs/en/reference/configuration.md';
const row = (key, value, words = 'x', level = 'Promised') =>
  `| \`${key}\` | ${level} | \`Duration\` | ${value && `\`${value}\``} | ${words} |`;

test('a duration that main code names is told when its value, its name or itself goes', () => {
  for (const [files, names] of [
    // The three of #10628: a constant that hands its value on under another name, a property, a constant.
    [
      [
        file(
          SINK,
          '-        val DEFAULT_RECHECK: Duration = 15.minutes',
          '+        val DEFAULT_RECHECK: Duration = ClickHouseSinkOptions.DEFAULT_RECHECK_INTERVAL',
        ),
        file(OPTIONS, '+        val DEFAULT_RECHECK_INTERVAL = 1.hours'),
      ],
      ['DEFAULT_RECHECK'],
    ],
    [
      [
        file(
          OPTIONS,
          '-    val metadataTtl: Duration = Duration.ofMinutes(1),',
          '+    val metadataTtl: Duration = Duration.ofMinutes(5),',
        ),
      ],
      ['metadataTtl'],
    ],
    [
      [file(SINK, '-    private const val A = 1', '-  val B = 5.seconds')],
      ['B'],
    ],
    // One occurrence of two goes.
    [
      [
        file(
          SINK,
          '-val A = 5.seconds',
          '-val A = 5.seconds',
          '+val A = 5.seconds',
        ),
      ],
      ['A'],
    ],
    // Moved, in the file or to another, and indented anew.
    [
      [
        file(SINK, '-        val DEFAULT_RECHECK: Duration = 15.minutes'),
        file(OPTIONS, '+val DEFAULT_RECHECK = 15.minutes // moved'),
      ],
      [],
    ],
    // New ones, a comment, a test, a file nobody publishes, one without a patch.
    [[file(SINK, '+    val NEW = 5.seconds')], []],
    [[file(SINK, '- * val OLD = 5.seconds', '-// val OLD = 5.seconds')], []],
    [[file(SINK.replace('/main/', '/test/'), '-val A = 5.seconds')], []],
    [[file('test/simulation/src/main/kotlin/A.kt', '-val A = 5.seconds')], []],
    [[{ filename: SINK }], []],
  ])
    assert.deepEqual(
      changedDurations(files).map(({ name }) => name),
      names,
    );
});

test('a key is new or has another default; other words of its row are none', () => {
  const files = [
    file(
      PAGE,
      `-${row('wow.a', 'PT1S')}`,
      `+${row('wow.a', 'PT3S')}`,
      `-${row('wow.b', 'PT1S', 'old')}`,
      `+${row('wow.b', 'PT1S', 'new | words')}`,
      `-${row('wow.c', '')}`,
      `+${row('wow.c', 'PT1H')}`,
      `-${row('wow.gone', 'PT1S')}`,
      `+${row('wow.stores.<name>.new', '')}`,
    ),
    // Its Chinese twin says the same again.
    file(PAGE.replace('/en/', '/zh/'), `+${row('wow.zh', 'PT1S')}`),
  ];
  assert.deepEqual(changedKeys(files), {
    added: ['wow.stores.<name>.new'],
    defaults: [
      { name: 'wow.a', was: 'PT1S', level: 'Promised' },
      { name: 'wow.c', was: 'none', level: 'Promised' },
    ],
  });
  // As the page writes them.
  const page = readFileSync(join(ROOT, PAGE), 'utf8').match(/^\| `wow\..*$/gm);
  assert.ok(page.length > 300);
  assert.equal(
    changedKeys([file(PAGE, ...page.map(line => `+${line}`))]).added.length,
    page.length,
  );
  // Adding the Level column without changing any key's default reports no added key or changed default.
  assert.deepEqual(
    changedKeys([
      file(
        PAGE,
        '-| `wow.d` | `Duration` | `PT5S` | desc |',
        '+| `wow.d` | Tuning | `Duration` | `PT5S` | desc |',
      ),
    ]),
    { added: [], defaults: [] },
  );
});

test('the body says of each limit what it guards, and of each key where its gain is', () => {
  const files = [
    file(SINK, '-val DEFAULT_RECHECK = 15.minutes'),
    file(PAGE, `+${row('wow.x', 'PT1S')}`),
  ];
  const key = 'Key: `wow.x`; #10433';
  for (const [body, left] of [
    [null, 2],
    ['Limit: DEFAULT_RECHECK\nKey: wow.x', 2],
    [
      'Limit: `DEFAULT_RECHECK` 15 min -> 1 h; guards against a dropped view; Owner: 2026-12-23, in chat\n' +
        key,
      0,
    ],
    [
      `- **Limit:** DEFAULT_RECHECK: guards nothing, only renamed\r\n- ${key}\r\n`,
      0,
    ],
    // One line may name several.
    [`Limit: OTHER, DEFAULT_RECHECK; Owner: #10433\n${key}`, 0],
    [`Limit: DEFAULT_RECHECK tightens, a dropped view shows sooner\n${key}`, 0],
    [
      'Limit: DEFAULT_RECHECK; Owner: #10433\nKey: wow.x, https://github.com/o/r/issues/1',
      0,
    ],
    // Not of this one, not a word why, not filled in, not seen.
    [`Limit: DEFAULT_RECHECK tightens\n${key}`, 1],
    [`Limit: DEFAULT_RECHECK_INTERVAL; Owner: #10433\n${key}`, 1],
    [`Limit: DEFAULT_RECHECK guards nothing\n${key}`, 1],
    [`Limit: DEFAULT_RECHECK; Owner: <link>\n${key}`, 1],
    [`<!-- Limit: DEFAULT_RECHECK; Owner: #10433 -->\n${key}`, 1],
    [`\`\`\`\nLimit: DEFAULT_RECHECK; Owner: #10433\n\`\`\`\n${key}`, 1],
    [`The Limit: DEFAULT_RECHECK; Owner: #10433\n${key}`, 1],
  ])
    assert.equal(unsaidLimits(files, body).length, left, body);
  // A default that is not what it was, on the page of the other modules too.
  const other = file(
    PAGE.replace('configuration', 'module-configuration'),
    `-${row('wow.y', 'PT1S')}`,
    `+${row('wow.y', 'PT3S')}`,
  );
  assert.deepEqual(unsaidLimits([other], ''), [
    'Limit: wow.y PT1S -> <now>; guards <against what>; Owner: <link, or what and when>',
  ]);
  assert.deepEqual(
    unsaidLimits([other], 'Limit: wow.y; guards nothing, x'),
    [],
  );
  // A Tuning key default change needs a release-note Default: line without Owner: (#10497),
  // including when its Kotlin Duration property changes alongside it; Promised still needs Limit:.
  const tuningOnly = file(
    PAGE,
    `-${row('wow.executor.max-in-flight', '4096', 'x', 'Tuning')}`,
    `+${row('wow.executor.max-in-flight', '64', 'x', 'Tuning')}`,
  );
  assert.deepEqual(unsaidLimits([tuningOnly], ''), [
    'Default: wow.executor.max-in-flight 4096 -> <now>; <effect for release notes>',
  ]);
  assert.deepEqual(
    unsaidLimits(
      [tuningOnly],
      'Default: wow.executor.max-in-flight 4096 -> 64; caps concurrent lanes',
    ),
    [],
  );
  assert.equal(
    unsaidLimits(
      [tuningOnly],
      'Default: wow.executor.max-in-flight 4096 -> <now>; <effect>',
    ).length,
    1,
  );
  const tuningDuration = [
    file(
      'host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/ClusterProperties.kt',
      '-    var leaseTtl: Duration = Duration.ofSeconds(10),',
      '+    var leaseTtl: Duration = Duration.ofSeconds(15),',
    ),
    file(
      PAGE,
      `-${row('wow.cluster.lease-ttl', 'PT10S', 'x', 'Tuning')}`,
      `+${row('wow.cluster.lease-ttl', 'PT15S', 'x', 'Tuning')}`,
    ),
  ];
  assert.deepEqual(unsaidLimits(tuningDuration, ''), [
    'Default: wow.cluster.lease-ttl PT10S -> <now>; <effect for release notes>',
  ]);
  assert.deepEqual(
    unsaidLimits(
      tuningDuration,
      'Default: wow.cluster.lease-ttl PT10S -> PT15S; reduces lease churn',
    ),
    [],
  );
  // An unrelated Kotlin Duration sharing a leaf name (e.g. CoSecIdentity.ttl beside wow.shared-states.ttl)
  // still requires Limit: even when its old duration happens to match.
  const unrelatedSameLeaf = [
    file(
      'edge/cosec/src/main/kotlin/me/ahoo/wow/cosec/CoSecIdentity.kt',
      '-    val ttl: Duration = Duration.ofHours(1),',
      '+    val ttl: Duration = Duration.ofHours(24),',
    ),
    file(
      'edge/cosec/src/main/kotlin/me/ahoo/wow/cosec/OtherIdentity.kt',
      '-    val ttl: Duration = Duration.ofMinutes(1),',
      '+    val ttl: Duration = Duration.ofMinutes(2),',
    ),
    file(
      PAGE,
      `-${row('wow.shared-states.ttl', 'PT1M', 'x', 'Tuning')}`,
      `+${row('wow.shared-states.ttl', 'PT2M', 'x', 'Tuning')}`,
    ),
  ];
  assert.deepEqual(
    unsaidLimits(
      unrelatedSameLeaf,
      'Default: wow.shared-states.ttl PT1M -> PT2M; keeps states longer',
    ),
    [
      'Limit: ttl Duration.ofHours(1) -> <now>; guards <against what>; Owner: <link, or what and when>',
      'Limit: ttl Duration.ofMinutes(1) -> <now>; guards <against what>; Owner: <link, or what and when>',
    ],
  );
  const demotedDefault = file(
    PAGE,
    `-${row('wow.demoted', 'PT1S', 'x', 'Promised')}`,
    `+${row('wow.demoted', 'PT3S', 'x', 'Tuning')}`,
  );
  assert.equal(unsaidLimits([demotedDefault], '').length, 1);
  assert.match(unsaidLimits([demotedDefault], '')[0], /^Limit: wow\.demoted /);
  const promotedDefault = file(
    PAGE,
    `-${row('wow.promoted', 'PT1S', 'x', 'Tuning')}`,
    `+${row('wow.promoted', 'PT3S', 'x', 'Promised')}`,
  );
  assert.equal(unsaidLimits([promotedDefault], '').length, 1);
  assert.match(
    unsaidLimits([promotedDefault], '')[0],
    /^Limit: wow\.promoted /,
  );
  // What is asked for, copied and filled in, is enough.
  const asked = unsaidLimits(files, '')
    .join('\n')
    .replace('<now>', '1 h')
    .replace('<against what>', 'against a dropped view')
    .replace(/<link.*?>/, '#1')
    .replace(/#<.*?>/, '#2');
  assert.deepEqual(unsaidLimits(files, asked), []);
});

test('an assertion or a test that goes is told, and one that moves is not', () => {
  const kt = SINK.replace('/main/', '/test/').replace('.kt', 'Test.kt');
  assert.deepEqual(
    droppedAssertions([
      file(
        kt,
        '-    fun `default recheck interval should be 15 minutes`(): Unit =',
        '-            ClickHouseSink.DEFAULT_RECHECK.assert().isEqualTo(15.minutes)',
        '-            assertThrownBy<IllegalStateException> { sink.write() }',
        '-        val sink = sink()',
        '-        moved.assert().isTrue()',
      ),
      file(
        kt.replace('/test/', '/integrationTest/'),
        '+ moved.assert().isTrue()',
      ),
      file(
        'typescript/wow-client/test/a.test.ts',
        "-  it('x', () => {",
        '-  expect(a).toBe(1);',
      ),
      file(SINK, '-  x.assert().isTrue()'),
    ]).map(({ line }) => line),
    [
      'fun `default recheck interval should be 15 minutes`(): Unit =',
      'ClickHouseSink.DEFAULT_RECHECK.assert().isEqualTo(15.minutes)',
      'assertThrownBy<IllegalStateException> { sink.write() }',
      "it('x', () => {",
      'expect(a).toBe(1);',
    ],
  );
});

test('a surface that loses a line does not go with a bare "None."', () => {
  const dump = [file('core/spi/api/spi.api', '-\tpublic fun gone ()V')];
  const template = readFileSync(
    join(ROOT, '.github/PULL_REQUEST_TEMPLATE'),
    'utf8',
  );
  for (const [body, found] of [
    [template, 1],
    ['## Breaking\n\nNone.\n\n## Review\n', 1],
    ['## Breaking\r\n\r\n_None_\r\n', 1],
    ['## Breaking\n\nNone. Only a synthetic constructor goes.', 0],
    ['## Breaking\n\nNone.\n\nOnly a synthetic constructor goes.', 0],
    [
      template.replace(
        /(## Breaking\s+)None\./,
        '$1None. Only a synthetic constructor goes.',
      ),
      0,
    ],
    ['## Breaking\n\n`gone` goes.', 0],
    ['- [x] **Breaking**: x', 0],
    // The section says no more than "None.", or is empty, or is not there.
    ['## Breaking\n\nNo breaking changes.', 1],
    ['## Breaking\n\n## Review\n', 1],
    ['', 1],
    [null, 1],
  ])
    assert.equal(unexplainedBreaks(dump, body).length, found, body);
  assert.deepEqual(unexplainedBreaks([file(SINK, '-a')], template), []);
});

test('what is not as it was at the read commit counts, and a merge of the base does not', () => {
  const read = [
    { ...file(SINK, ' a', '-b', '+c', '+d'), additions: 2, deletions: 1 },
  ];
  const count = (...now) => unreadLines(now, read);
  assert.equal(count(...read), 0);
  // The base moved it down the file.
  const patch = read[0].patch.replace('-1,3 +1,3', '-90,3 +91,3');
  assert.notEqual(patch, read[0].patch);
  assert.equal(count({ ...read[0], patch }), 0);
  assert.equal(count(file(SINK, ' a', '-b', '+c', '+e')), 2);
  // The same lines in another order, or under another indent, do something else.
  assert.equal(count(file(SINK, ' a', '-b', '+d', '+c')), 1);
  assert.equal(count(file(SINK, ' a', '-b', '+c', '+  d')), 2);
  // And so does a line that moves past one that stays.
  assert.equal(count(file(SINK, '-b', '+c', '+d', ' a')), 1);
  assert.equal(count(...read, file(OPTIONS, '+x')), 1);
  // A change that was read and is gone may be the guard of what stayed.
  assert.equal(count(), 3);

  // Of what GitHub gives no patch, its blob tells.
  const blob = (sha, more) => [{ filename: SINK, sha, ...more }];
  const lines = { additions: 4000, deletions: 1 };
  assert.equal(unreadLines(blob('a', lines), blob('a')), 0);
  assert.equal(unreadLines(blob('b', lines), blob('a')), 4001);
  assert.equal(unreadLines(blob('b', lines), []), 4001);
  assert.equal(unreadLines(blob('b', { patch: '+x' }), blob('a')) > 0, true);

  for (const [body, commits] of [
    ['Since: 4da60260d9 repairs of findings 1 and 3', ['4da60260d9']],
    ['- **Since:** `4da60260d9`: words only', ['4da60260d9']],
    ['Since: 4da60260d9 a\nSince: bb61cef281 b', ['4da60260d9', 'bb61cef281']],
    ['Since: 4da60260d9', []],
    ['Since: 4da60260d9 <what the commits after the read one do>', []],
    ['Since: 4da602 repairs', []],
    [null, []],
  ])
    assert.deepEqual(saidSince(body), commits, body);
});
