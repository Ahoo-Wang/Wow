/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { test } from 'node:test';
import { trackedFiles } from './docs-layout.mjs';
import {
  ARTIFACT_EXCEPTIONS,
  abiNames,
  artifactProblems,
  blocks,
  isSampled,
  knownArtifacts,
  protocolSampleProblems,
  publishedArtifacts,
  sampleProblems,
  sampleText,
  syncSamples,
} from './docs-samples.mjs';

const root = mkdtempSync(join(tmpdir(), 'docs-samples-'));
mkdirSync(join(root, 'src'), { recursive: true });
writeFileSync(
  join(root, 'src/Account.kt'),
  `/*
 * License.
 */

package bank

class Account {
    // region open
    fun open() {
        // region inner
        state = OPEN
        // endregion
    }
    // endregion
}
`,
);

const page = (...lines) => lines.join('\n');

test('a whole-file sample shows the file without its license header and region markers', () => {
  assert.equal(
    sampleText(
      '/*\n * License.\n */\n\npackage a\n// region x\nval x = 1\n// endregion\n',
    ),
    'package a\nval x = 1',
  );
});

test('a region sample shows the region without its common indentation', () => {
  assert.equal(
    sampleText(
      'class A {\n    // region open\n    fun open() {\n        // region inner\n        x()\n        // endregion\n    }\n    // endregion\n}',
      'open',
    ),
    'fun open() {\n    x()\n}',
  );
  assert.equal(
    sampleText('# region keys\nwow:\n  service: bank\n# endregion\n', 'keys'),
    'wow:\n  service: bank',
  );
  assert.equal(sampleText('val a = 1', 'missing'), undefined);
});

test('a sample equal to its source passes', () => {
  const text = page(
    '<!-- sample: src/Account.kt#open -->',
    '',
    '```kotlin',
    'fun open() {',
    '    state = OPEN',
    '}',
    '```',
  );
  assert.deepEqual(sampleProblems('p.md', text, root), []);
});

test('a sample that drifted from its source fails', () => {
  const text = page(
    '<!-- sample: src/Account.kt#open -->',
    '```kotlin',
    'fun open() = Unit',
    '```',
  );
  assert.match(
    sampleProblems('p.md', text, root)[0],
    /^p\.md:2: the sample differs from src\/Account\.kt#open/,
  );
});

test('a sample of a missing file or region fails', () => {
  assert.match(
    sampleProblems(
      'p.md',
      page('<!-- sample: src/Gone.kt -->', '```kotlin', 'x', '```'),
      root,
    )[0],
    /src\/Gone\.kt does not exist/,
  );
  assert.match(
    sampleProblems(
      'p.md',
      page('<!-- sample: src/Account.kt#close -->', '```kotlin', 'x', '```'),
      root,
    )[0],
    /has no region close/,
  );
});

test('a whole Kotlin or Java file must be a sample or say it is a fragment', () => {
  const whole = page('```kotlin', 'package bank', '', 'class Account', '```');
  assert.match(
    sampleProblems('p.md', whole, root)[0],
    /^p\.md:1: a kotlin block with a package or import line is a whole file/,
  );
  assert.match(
    sampleProblems('p.md', page('```java', 'import a.B;', '```'), root)[0],
    /a java block/,
  );
  assert.deepEqual(
    sampleProblems('p.md', page('<!-- sample: fragment -->', '', whole), root),
    [],
  );
  // A snippet without package or import lines, and other languages, are free.
  assert.deepEqual(
    sampleProblems(
      'p.md',
      page(
        '```kotlin',
        'val x = 1',
        '```',
        '```ts',
        "import {a} from 'b'",
        '```',
      ),
      root,
    ),
    [],
  );
});

test('a sample comment applies only to the block right after it', () => {
  const text = page(
    '<!-- sample: fragment -->',
    'Some prose.',
    '',
    '```kotlin',
    'import a.B',
    '```',
  );
  assert.match(sampleProblems('p.md', text, root)[0], /is a whole file/);
});

test('the check reads the pages, the root READMEs and the Skills, not their evals', () => {
  assert.ok(isSampled('documentation/docs/en/start/quickstart.md'));
  assert.ok(isSampled('README.zh-CN.md'));
  assert.ok(isSampled('skills/wow-develop/references/model.md'));
  assert.ok(
    !isSampled('skills/wow-develop/evals/a01-develop-aggregate/prompt.md'),
  );
  assert.ok(!isSampled('documentation/designs/README.md'));
  assert.ok(!isSampled('typescript/wow-client/README.md'));
  assert.ok(trackedFiles().some(isSampled));
});

test('the ABI dumps declare types, their members, and the top-level names of their facades', () => {
  const declared = abiNames([
    `public abstract interface annotation class me/ahoo/wow/api/annotation/AggregateRoot : java/lang/annotation/Annotation {
}

public final class me/ahoo/wow/api/query/dsl/QueryDsl {
	public static final fun pagedQuery (Lkotlin/jvm/functions/Function1;)Lme/ahoo/wow/api/query/PagedQuery;
}

public final class me/ahoo/wow/api/Scope$Companion {
	public final fun getGlobal ()Lme/ahoo/wow/api/Scope;
}
`,
  ]);
  assert.ok(declared('me.ahoo.wow.api.annotation.AggregateRoot'));
  assert.ok(declared('me.ahoo.wow.api.annotation'));
  assert.ok(declared('me.ahoo.wow.api.query.dsl.pagedQuery'));
  assert.ok(declared('me.ahoo.wow.api.Scope.Companion.global'));
  assert.ok(!declared('me.ahoo.wow.api.query.dsl.listQuery'));
  assert.ok(!declared('me.ahoo.wow.command.CommandGateway'));
});

test('a block that is no sample imports from Wow only what the ABI dumps declare', () => {
  const declared = name =>
    name === 'me.ahoo.wow.api.annotation.AggregateRoot' ||
    name === 'me.ahoo.wow.api';
  const fragment = (...imports) =>
    page(
      '<!-- sample: fragment -->',
      '```kotlin',
      ...imports.map(name => `import ${name}`),
      '```',
    );
  assert.deepEqual(
    sampleProblems(
      'p.md',
      fragment(
        'me.ahoo.wow.api.annotation.AggregateRoot',
        'me.ahoo.wow.api.*',
        'kotlin.time.Duration',
      ),
      root,
      declared,
    ),
    [],
  );
  assert.deepEqual(
    sampleProblems(
      'p.md',
      fragment('me.ahoo.wow.command.CommandGateway as Gateway'),
      root,
      declared,
    ),
    [
      'p.md:2: me.ahoo.wow.command.CommandGateway is not in the ABI dump of any published module',
    ],
  );
  // A snippet without the fragment comment too; a 9.x block, as a migration shows it, is not read.
  assert.match(
    sampleProblems(
      'p.md',
      page('```java', 'import static me.ahoo.wow.Gone.gone;', '```'),
      root,
      declared,
    )[0],
    /me\.ahoo\.wow\.Gone\.gone is not/,
  );
  assert.deepEqual(
    sampleProblems(
      'p.md',
      page(
        '<!-- sample: 9.x -->',
        '```kotlin',
        'import me.ahoo.wow.command.CommandGateway',
        '```',
      ),
      root,
      declared,
    ),
    [],
  );
});

test('the published artifacts are the modules with an ABI dump, the libraries without one, the BOM and wow-dependencies', () => {
  const published = publishedArtifacts();
  for (const artifact of [
    'wow-kernel',
    'wow-spring-boot',
    'wow-mongo',
    'wow-test',
    'wow-migrate-data',
    'wow-manifest-tools',
    'wow-bom',
    'wow-dependencies',
  ])
    assert.ok(published.has(artifact), artifact);
  // Neither a 9.x artifact nor a module a release does not publish: a platform service, a tool, an example.
  for (const gone of [
    'wow-test-dsl',
    'wow-spring-boot-starter',
    'wow-redis',
    'wow-core',
    'wow-ops-server',
    'wow-view-store-server',
    'wow-architecture',
    'wow-code-coverage-report',
  ])
    assert.ok(!published.has(gone), gone);
});

test('the command holds the repository: its pages pass', () => {
  const out = execFileSync(
    process.execPath,
    [fileURLToPath(new URL('./docs-samples.mjs', import.meta.url))],
    { encoding: 'utf8' },
  );
  assert.match(out, /The documentation samples match their sources/);
});

test('the exceptions are named, each with what it is, and are known beside the packages and the Skills', () => {
  assert.deepEqual(
    [...ARTIFACT_EXCEPTIONS.keys()],
    ['wow-project-template', 'wow-view-store-server'],
  );
  for (const what of ARTIFACT_EXCEPTIONS.values()) assert.ok(what.length > 0);
  const known = knownArtifacts();
  for (const name of [
    'wow-project-template',
    'wow-view-store-server',
    'wow-view-engine',
    'wow-client',
    'wow-migrate',
  ])
    assert.ok(known.has(name), name);
});

test('a Skill names an artifact 10.x does not publish only as 9.x', () => {
  const known = new Set(['wow-spring-boot', 'wow-mongo']);
  assert.deepEqual(
    artifactProblems(
      'p.md',
      page(
        '| Wow | Keep the base `wow-spring-boot-starter`. |',
        '',
        'Use `wow-spring-boot` and `wow-mongo`; the 9.x `wow-redis` is gone.',
        '| 9.x | V10 |',
        '|---|---|',
        '| `wow-spring-boot-starter` with `mongo-support` | `wow-spring-boot`, `wow-mongo` |',
        '| `wow-core` | `wow-runtime` |',
        '`wow-dispatch-N` threads, the project `:wow-spring`, `@ahoo-wang/wow-react`, `wow-spring-boot-x`',
        '`implementation("me.ahoo.wow:wow-redis")`, `me.ahoo.wow:wow-mongo`',
      ),
      known,
    ),
    [
      'p.md:1: wow-spring-boot-starter is no artifact a 10.x release publishes; name it as 9.x, or name the V10 module',
      'p.md:7: wow-runtime is no artifact a 10.x release publishes; name it as 9.x, or name the V10 module',
      'p.md:8: wow-spring-boot-x is no artifact a 10.x release publishes; name it as 9.x, or name the V10 module',
      'p.md:9: wow-redis is no artifact a 10.x release publishes; name it as 9.x, or name the V10 module',
    ],
  );
  // The 9.x column is the first only: a name in the V10 column is held.
  assert.deepEqual(
    artifactProblems(
      'p.md',
      page('| Before | After |', '|---|---|', '| `wow-core` | x |'),
      known,
    ).length,
    1,
  );
});

test('a SQL section sample extracts between -- == markers without the markers', () => {
  const sql = page(
    '-- == wow_format ==',
    'CREATE TABLE wow_format (v int);',
    '',
    '-- == event_log_aggregate ==',
    'CREATE TABLE "wow_log__shop__order" (',
    '    partition integer NOT NULL',
    ');',
    '',
    '-- == snapshot ==',
    'CREATE TABLE snap (id text);',
  );
  assert.equal(
    sampleText(sql, 'event_log_aggregate'),
    'CREATE TABLE "wow_log__shop__order" (\n    partition integer NOT NULL\n);',
  );
  assert.equal(sampleText(sql, 'missing_section'), undefined);
});

test('a JSON dot-path sample preserves exact decimal scales and formats cleanly', () => {
  const json = `{
  "log_stream_write" : {
    "amount" : 19.50,
    "empty_obj" : { },
    "empty_arr" : [ ],
    "nested" : {
      "items" : [ {
        "k" : "v"
      } ]
    }
  }
}`;
  assert.equal(
    sampleText(json, 'log_stream_write'),
    page(
      '{',
      '  "amount": 19.50,',
      '  "empty_obj": {},',
      '  "empty_arr": [],',
      '  "nested": {',
      '    "items": [',
      '      {',
      '        "k": "v"',
      '      }',
      '    ]',
      '  }',
      '}',
    ),
  );
  assert.equal(
    sampleText(json, 'log_stream_write.nested.items'),
    page('[', '  {', '    "k": "v"', '  }', ']'),
  );
  assert.equal(sampleText(json, 'log_stream_write.missing'), undefined);
  assert.equal(sampleText('{"a": bogus}', 'a'), undefined);
  assert.equal(sampleText('{"a": 1}', 'toString'), undefined);
});

test('syncSamples rewrites drifted sample blocks from their live sources and leaves fragments alone', () => {
  const md = page(
    '<!-- sample: src/Account.kt#open -->',
    '',
    '```kotlin',
    'stale()',
    '```',
    '',
    '<!-- sample: fragment -->',
    '```kotlin',
    'keep()',
    '```',
  );
  assert.equal(
    syncSamples(md, root),
    page(
      '<!-- sample: src/Account.kt#open -->',
      '',
      '```kotlin',
      'fun open() {',
      '    state = OPEN',
      '}',
      '```',
      '',
      '<!-- sample: fragment -->',
      '```kotlin',
      'keep()',
      '```',
    ),
  );
});

test('empty fenced blocks are allowed only for resolvable live frozen/protocol samples on site pages', () => {
  const fake = mkdtempSync(join(tmpdir(), 'docs-live-empty-'));
  mkdirSync(join(fake, 'backends/mongo/src/test/resources/frozen'), {
    recursive: true,
  });
  writeFileSync(
    join(fake, 'backends/mongo/src/test/resources/frozen/mongo-documents.json'),
    '{\n  "log_stream" : { "amount" : 19.50 }\n}\n',
  );
  const validLive = page(
    '<!-- sample: backends/mongo/src/test/resources/frozen/mongo-documents.json#log_stream -->',
    '',
    '```json',
    '```',
  );
  assert.deepEqual(
    sampleProblems(
      'documentation/docs/en/reference/protocols.md',
      validLive,
      fake,
    ),
    [],
  );
  // Outside documentation/docs/ (e.g. README or Skills), empty live fences are not expanded by VitePress and must fail.
  assert.match(
    sampleProblems('README.md', validLive, fake)[0],
    /the sample differs from backends\/mongo\/src\/test\/resources\/frozen\/mongo-documents\.json#log_stream/,
  );
  assert.match(
    sampleProblems('skills/wow-develop/SKILL.md', validLive, fake)[0],
    /the sample differs from backends\/mongo\/src\/test\/resources\/frozen\/mongo-documents\.json#log_stream/,
  );
  // `--write` mode (`expandEmptyLive: false`) keeps empty live fences empty; VitePress expands them.
  assert.equal(
    syncSamples(validLive, fake, { expandEmptyLive: false }),
    validLive,
  );
  assert.ok(syncSamples(validLive, fake).includes('"amount": 19.50'));
  // Missing selector still fails even with an empty fence.
  const missingRegion = page(
    '<!-- sample: backends/mongo/src/test/resources/frozen/mongo-documents.json#log_missing -->',
    '```json',
    '```',
  );
  assert.match(
    sampleProblems(
      'documentation/docs/en/reference/protocols.md',
      missingRegion,
      fake,
    )[0],
    /has no region log_missing/,
  );
  // Non-live Kotlin sample with an empty fence still fails even on a site page.
  const emptyKotlin = page(
    '<!-- sample: src/Account.kt#open -->',
    '```kotlin',
    '```',
  );
  assert.match(
    sampleProblems(
      'documentation/docs/en/guide/aggregates.md',
      emptyKotlin,
      root,
    )[0],
    /the sample differs from src\/Account\.kt#open/,
  );
});

test('protocolSampleProblems dynamically discovers new log samples and fails when protocols.md omits them', () => {
  const fake = mkdtempSync(join(tmpdir(), 'docs-proto-'));
  mkdirSync(join(fake, 'core/runtime/src/test/resources/protocols'), {
    recursive: true,
  });
  mkdirSync(join(fake, 'backends/postgres/src/test/resources/frozen'), {
    recursive: true,
  });
  mkdirSync(join(fake, 'backends/mongo/src/test/resources/frozen'), {
    recursive: true,
  });
  mkdirSync(join(fake, 'documentation/docs/en/reference'), { recursive: true });
  mkdirSync(join(fake, 'documentation/docs/zh/reference'), { recursive: true });
  writeFileSync(
    join(fake, 'core/runtime/src/test/resources/protocols/state-event.json'),
    '{}\n',
  );
  writeFileSync(
    join(fake, 'backends/postgres/src/test/resources/frozen/postgres-ddl.sql'),
    '-- == event_log_aggregate ==\nCREATE TABLE t();\n-- == event_log_registry_and_partitions ==\nCREATE TABLE r();\n',
  );
  writeFileSync(
    join(fake, 'backends/mongo/src/test/resources/frozen/mongo-documents.json'),
    '{\n  "log_counter" : {},\n  "log_stream" : {},\n  "log_extra" : {}\n}\n',
  );
  writeFileSync(
    join(fake, 'documentation/docs/en/reference/protocols.md'),
    '<!-- sample: core/runtime/src/test/resources/protocols/state-event.json -->\n```json\n{}\n```\n',
  );
  writeFileSync(
    join(fake, 'documentation/docs/zh/reference/protocols.md'),
    '# empty\n',
  );
  const problems = protocolSampleProblems(fake);
  assert.ok(
    problems.some(p =>
      p.includes(
        'documentation/docs/en/reference/protocols.md: missing sample backends/postgres/src/test/resources/frozen/postgres-ddl.sql#event_log_aggregate',
      ),
    ),
    problems.join('\n'),
  );
  assert.ok(
    problems.some(p =>
      p.includes(
        'documentation/docs/en/reference/protocols.md: missing sample backends/mongo/src/test/resources/frozen/mongo-documents.json#log_extra',
      ),
    ),
    problems.join('\n'),
  );
  assert.ok(
    !problems.some(
      p =>
        p.includes('#log_counter') ||
        p.includes('#event_log_registry_and_partitions'),
    ),
    problems.join('\n'),
  );
  assert.ok(
    problems.some(p =>
      p.includes(
        'documentation/docs/zh/reference/protocols.md: missing sample core/runtime/src/test/resources/protocols/state-event.json',
      ),
    ),
    problems.join('\n'),
  );
});

test('blocks recognizes indented fences, tilde fences, longer closing fences, and nested fences', () => {
  const md = page(
    '- List item:',
    '',
    '  ```yaml',
    '  wow:',
    '    backend: postgres',
    '  ````',
    '',
    '~~~kotlin',
    'import me.ahoo.wow.Gone',
    '~~~~',
    '',
    '````md',
    '```kotlin',
    'inner',
    '```',
    '````',
    '',
    'Inline ```not-a-fence``` stays prose.',
  );
  assert.deepEqual(
    blocks(md).map(({ line, info, body }) => ({ line, info, body })),
    [
      { line: 3, info: 'yaml', body: 'wow:\n  backend: postgres' },
      { line: 8, info: 'kotlin', body: 'import me.ahoo.wow.Gone' },
      { line: 12, info: 'md', body: '```kotlin\ninner\n```' },
    ],
  );
  const declared = () => false;
  assert.equal(
    sampleProblems('p.md', md, root, declared).some(p =>
      p.includes('p.md:8: me.ahoo.wow.Gone is not in the ABI dump'),
    ),
    true,
  );
  // Indented sample comment + indented fence sync cleanly while preserving indentation.
  const indentedSample = page(
    '- Step:',
    '',
    '  <!-- sample: src/Account.kt#open -->',
    '  ```kotlin',
    '  stale()',
    '  ```',
  );
  assert.equal(
    syncSamples(indentedSample, root),
    page(
      '- Step:',
      '',
      '  <!-- sample: src/Account.kt#open -->',
      '  ```kotlin',
      '  fun open() {',
      '      state = OPEN',
      '  }',
      '  ```',
    ),
  );
});
