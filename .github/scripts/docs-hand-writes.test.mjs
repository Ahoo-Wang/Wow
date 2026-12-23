/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  ALLOWED,
  handWriteProblems,
  kotlinStrings,
  READ_POSITION,
  writesInMessages,
  writesOnPage,
} from './docs-hand-writes.mjs';

const ROOT = fileURLToPath(new URL('../..', import.meta.url));
const span = code =>
  code.includes('`') ? `Run \`\`${code}\`\` then.` : `Run \`${code}\` then.`;
const block = code => `Run this:\n\n\`\`\`sql\n${code}\n\`\`\`\n`;

// Each statement stood on a page until #10350, or is one of its kind.
const WRITES = [
  `DELETE FROM wow_checkpoint WHERE incarnation = '<old id>'`,
  `UPDATE wow_checkpoint SET position = 0`,
  `INSERT INTO wow_log_aggregate (context, aggregate) VALUES ('shop', 'order')`,
  `INSERT INTO "public"."wow_timer_aggregate" SELECT 'shop'`,
  'INSERT INTO `default`.`wow_catalog` FORMAT JSONEachRow',
  'TRUNCATE TABLE wow_snapshot__shop__order',
  'DROP TABLE IF EXISTS wow_log__shop__order',
  'ALTER TABLE <db>.<ctx>__<agg>__state DELETE WHERE 1',
  `COPY wow_checkpoint FROM 'wow_checkpoint.csv'`,
  'db.wow_checkpoint.deleteMany({ incarnation: "<old id>" })',
  'db.getCollection("wow_log__shop__order").insertOne({ gap: "recovered" })',
  `db['wow_claim__shop__order'].drop()`,
  "UPDATE wow_checkpoint AS c SET incarnation = '<id>' WHERE c.service = 'shop'",
  'TRUNCATE order_summary, wow_checkpoint',
  'ALTER TABLE <db>.wow_catalog DROP PARTITION tuple()',
  'db.getSiblingDB("shop").wow_checkpoint.deleteMany({ service: "shop" })',
  'mongoimport --db shop --collection wow_checkpoint wow_checkpoint.json',
  'deleteMany({claimed_at: {$lt: <cutoff>}})',
  'db.runCommand({ delete: "wow_lease", deletes: [] })',
  'db.wow_claim__shop__order.createIndex({ claimed_at: 1 }, { expireAfterSeconds: 60 })',
];

test('a statement that writes to a table of Wow is found in a span, a block and plain words', () => {
  for (const write of WRITES) {
    assert.deepEqual(
      writesOnPage(span(write)),
      [{ line: 1, write }],
      `span: ${write}`,
    );
    assert.deepEqual(
      writesOnPage(block(write)),
      [{ line: 4, write }],
      `block: ${write}`,
    );
    assert.equal(
      writesOnPage(`Run ${write.replaceAll('`', '')}\n`).length,
      1,
      `words: ${write}`,
    );
  }
  assert.equal(
    writesOnPage(span('delete from wow_topic_incarnation')).length,
    1,
  );
});

test('a statement is told whole, on its own line', () => {
  const page = [
    '# Repair',
    '',
    '```js',
    'db.orders.find()',
    '',
    'db.getCollection("wow_log__shop__order").insertOne(',
    '  { gap: "recovered" },',
    ')',
    '```',
    '',
    'Then `DELETE FROM wow_lease` and `DELETE FROM wow_checkpoint`.',
  ].join('\n');
  assert.deepEqual(writesOnPage(page), [
    {
      line: 6,
      write:
        'db.getCollection("wow_log__shop__order").insertOne( { gap: "recovered" }, )',
    },
    { line: 11, write: 'DELETE FROM wow_lease' },
    { line: 11, write: 'DELETE FROM wow_checkpoint' },
  ]);
});

test('a block without a line hides nothing after it', () => {
  const page = '```\n```\nRun `DELETE FROM wow_lease`.\n';
  assert.deepEqual(writesOnPage(page), [
    { line: 3, write: 'DELETE FROM wow_lease' },
  ]);
});

test('what writes no row of Wow passes, as the pages give it', () => {
  for (const code of [
    // Reads, an export among them.
    'SELECT writer, count() FROM <db>.wow_catalog GROUP BY writer',
    `\\copy (SELECT * FROM wow_checkpoint WHERE service = '<service>') TO 'wow_checkpoint.csv' CSV HEADER`,
    `mongoexport --collection wow_checkpoint --query '{"service": "<service>"}'`,
    'db.wow_lease.countDocuments({ version: { $exists: false } })',
    // The schema, which holds no row.
    'CREATE TABLE IF NOT EXISTS `default`.`wow_catalog`',
    'ALTER TABLE <db>.wow_catalog ADD CONSTRAINT IF NOT EXISTS writer_is_the_account CHECK writer = currentUser()',
    'ALTER TABLE <db>.<ctx>__<agg>__state MATERIALIZE COLUMN <column>',
    'ALTER TABLE wow_snapshot__<context>__<aggregate> SET (fillfactor = 80);',
    'db.wow_log__shop__order.createIndex({ partition: 1 })',
    // Grants and the names of actions.
    'REVOKE INSERT ON <db>.wow_catalog FROM <account>',
    'GRANT SELECT, INSERT, UPDATE, DELETE ON wow_checkpoint TO shop',
    'drop()',
    'deleteMany',
    // Tables that are not Wow's.
    'DELETE FROM order_summary WHERE id = ?',
    'db.order_summary.deleteMany({ tenant: "t" })',
    'CREATE SETTINGS PROFILE IF NOT EXISTS wow_sink SETTINGS insert_distributed_sync = 1 TO wow',
  ]) {
    assert.deepEqual(writesOnPage(span(code)), [], `span: ${code}`);
    assert.deepEqual(writesOnPage(block(code)), [], `block: ${code}`);
  }
  assert.deepEqual(
    writesOnPage(
      'The account needs `insert` on `wow_log_aggregate`, and `UPDATE` on `wow_checkpoint`. Who may insert into wow_catalog (the sinks) is trusted.',
    ),
    [],
  );
});

test('the strings of a Kotlin source are whole, and code and comments are none', () => {
  const source = [
    '/** "a comment" */',
    "val quote = '\"'",
    'error(',
    '    "one ${names.joinToString("; ") { "<$it>" }} " +',
    '        "two \\"three\\"",',
    '    "four",',
    ')',
    'val raw = """five "six"""" // "seven"',
  ].join('\n');
  assert.deepEqual(kotlinStrings(source), [
    {
      line: 4,
      text: 'one ${names.joinToString("; ") { "<$it>" }} two \\"three\\"',
    },
    { line: 6, text: 'four' },
    { line: 8, text: 'five "six"' },
  ]);
});

test('a message that tells its reader to write is found', () => {
  // The first nine are what the stores printed until #10350.
  for (const [message, write] of [
    [
      'Once no collection of $context holds one, insert the placeholder {_id: 1} into $where',
      'insert the placeholder',
    ],
    [
      `Let the store's account insert into \${MongoEventLog.REGISTRY}, or insert $written into it.`,
      'insert $written into',
    ],
    [
      'To record it now, insert {_id: \\"$name\\", context: \\"$context\\"} into the registry',
      'insert {_id: "$name", context: "$context"}',
    ],
    [
      'Their timers would not be read as due. Restore their record(s) in $REGISTRY ({_id, context})',
      'Restore their record(s) in',
    ],
    [
      `Insert them as Wow's schema does (\${tables.initializePartitions(partitions)}), or let ddl auto`,
      'Insert them',
    ],
    [
      `Grant INSERT on \${TABLES.REGISTRY}, or insert its record: ('$context', '\${table.base}')`,
      'insert its record',
    ],
    [
      'the way out for each group: 1. adopt them, 2. from the start',
      'adopt them',
    ],
    [
      "read from the start: delete them with the page's statement",
      'delete them',
    ],
    [
      'restore a consistent backup, or reset the checkpoints to match the restored log',
      'reset the checkpoints',
    ],
    [
      'to go on from here run DELETE FROM $CHECKPOINTS WHERE partition = 3',
      'DELETE FROM $',
    ],
  ])
    assert.deepEqual(
      writesInMessages(`logger.warn { "${message}" }`),
      [{ line: 1, write }],
      message,
    );
});

test('the SQL a store runs, a grant to give and what is no data of Wow pass', () => {
  for (const text of [
    'DELETE FROM $TABLE WHERE service = ? AND lease_group = ?',
    'INSERT INTO ${tables.partitions} (partition, sequence) SELECT p, 0 FROM generate_series(0, 3) p ON CONFLICT DO NOTHING',
    `Grant the store's account insert on $REGISTRY: the store then writes the record itself.`,
    `The store's account may not insert into the log collection $name`,
    'The analytics catalog cannot check who may insert into $TABLE, and checks nothing: $reason',
    'The catalog does not adopt its rows: its writer is not trusted',
    "The append's insert returned no rows.",
    'it only repeated the route: remove it and read command.ref.id',
    'Drop it, or restore its record with it.',
    'fix or delete ${baseline.name}, or run it again to record anew',
  ])
    assert.deepEqual(writesInMessages(`val text = "${text}"`), [], text);
});

test('only what is listed for a place stands there, and a listed one that is gone is told', () => {
  const files = {
    'docs/a.md': span('DELETE FROM wow_checkpoint'),
    'docs/b.md': span('DELETE FROM wow_checkpoint'),
    'skills/x/evals/c.md': span('DELETE FROM wow_checkpoint'),
    'deploy/alerts.yaml': 'summary: "run `DELETE FROM wow_lease`"',
    'platform/console/src/i18n.test.ts': '"DELETE FROM wow_lease"',
    'core/src/main/kotlin/A.kt': 'error("please go and delete them")',
    'core/src/test/kotlin/B.kt': 'error("please go and delete them")',
  };
  const problems = handWriteProblems(Object.keys(files), file => files[file], [
    {
      places: ['docs/a.md'],
      why: 'a reason',
      writes: ['DELETE FROM wow_checkpoint', 'DROP TABLE wow_lease'],
    },
  ]);
  assert.deepEqual(
    problems.map(problem => problem.replace(/ Nobody changes.*/, '')),
    [
      "docs/b.md:1: tells to write to Wow's data by hand: DELETE FROM wow_checkpoint.",
      "deploy/alerts.yaml:1: tells to write to Wow's data by hand: DELETE FROM wow_lease.",
      "core/src/main/kotlin/A.kt:1: tells to write to Wow's data by hand: delete them.",
      'docs/a.md: DROP TABLE wow_lease: is no longer there; take it out of ALLOWED',
    ],
  );
});

test('the writes of the fourth exception go when it ends', () => {
  const exceptions = readFileSync(
    join(ROOT, 'documentation/designs/exceptions.md'),
    'utf8',
  );
  assert.equal(
    ALLOWED.some(({ why }) => why === READ_POSITION),
    /^## .*读取位置.*（到 10\.1\.0）$/m.test(exceptions),
    'the entry of exceptions.md and what it allows end together',
  );
  assert.ok(ALLOWED.every(({ why, places }) => why && places.length > 0));
});
