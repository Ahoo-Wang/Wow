/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  annotationsPage,
  configurationGroups,
  configurationPage,
  firstSentence,
  frameworkErrors,
  javaType,
  keyLevelOf,
  plain,
  queryErrorCodes,
  referencePages,
  staleMessage,
  manifestObjects,
  publishedModules,
} from './docs-reference.mjs';
import { annotationsOf, markedDeclarations } from './docs-reference-kotlin.mjs';

test('prose loses the design records’ references, and a KDoc link reads as code outside code spans', () => {
  assert.equal(
    plain(
      'The backend (decision D110): `auto` takes [AggregateRoot] (review R3.5-1) or `wow.x.[a.b]` .',
    ),
    'The backend: `auto` takes `AggregateRoot` or `wow.x.[a.b]`.',
  );
  assert.equal(
    plain('An event log (axiom A1): it takes one.'),
    'An event log: it takes one.',
  );
  assert.equal(
    plain('Keep (the default) as it is.'),
    'Keep (the default) as it is.',
  );
});

test('the first sentence ends at a full stop before the next sentence', () => {
  assert.equal(firstSentence('A hook. It runs `a.b` later.'), 'A hook.');
  assert.equal(
    firstSentence('Calls `a.b()` and stops'),
    'Calls `a.b()` and stops',
  );
});

test('a property belongs to the group of its source type, else to the longest group above it', () => {
  const groups = configurationGroups({
    groups: [
      { name: 'wow', type: 'W' },
      { name: 'wow.calls', type: 'W$Calls', description: 'Calls.' },
      { name: 'wow.empty', type: 'W$Empty' },
    ],
    properties: [
      { name: 'wow.calls.timeout', sourceType: 'W$Calls' },
      { name: 'wow.backend', sourceType: 'W' },
      { name: 'wow.calls.contexts', sourceType: 'Other' },
      { name: 'wow.aggregates', sourceType: 'W' },
    ],
  });
  assert.deepEqual(
    groups.map(({ name, properties }) => [
      name,
      properties.map(property => property.name),
    ]),
    [
      ['wow', ['wow.aggregates', 'wow.backend']],
      ['wow.calls', ['wow.calls.contexts', 'wow.calls.timeout']],
    ],
  );
});

test('keyLevelOf reads tuning and experimental marks and configurationPage renders the Level column in both locales', () => {
  assert.deepEqual(keyLevelOf('Default backend.'), {
    level: 'promised',
    description: 'Default backend.',
  });
  assert.deepEqual(
    keyLevelOf(
      'Batch size. Tuning: may change or be removed in a 10.x minor release.',
    ),
    { level: 'tuning', description: 'Batch size.' },
  );
  assert.deepEqual(
    keyLevelOf(
      'CoSec mode. Experimental: may change or be removed in a 10.x minor release.',
    ),
    { level: 'experimental', description: 'CoSec mode.' },
  );
  const metadata = {
    groups: [{ name: 'wow', type: 'W' }],
    properties: [
      {
        name: 'wow.backend',
        type: 'java.lang.String',
        sourceType: 'W',
        defaultValue: 'auto',
        description: 'Default backend.',
      },
      {
        name: 'wow.batch',
        type: 'java.lang.Integer',
        sourceType: 'W',
        defaultValue: 16,
        description:
          'Batch size. Tuning: may change or be removed in a 10.x minor release.',
      },
      {
        name: 'wow.cosec.mode',
        type: 'java.lang.String',
        sourceType: 'W',
        description:
          'CoSec mode. Experimental: may change or be removed in a 10.x minor release.',
      },
    ],
  };
  const en = configurationPage('en', metadata);
  assert.match(en, /\| Key \| Level \| Type \| Default \| Description \|/);
  assert.match(
    en,
    /\| `wow\.backend` \| Promised \| `String` \| `auto` \| Default backend\. \|/,
  );
  assert.match(
    en,
    /\| `wow\.batch` \| Tuning \| `Integer` \| `16` \| Batch size\. \|/,
  );
  assert.match(
    en,
    /\| `wow\.cosec\.mode` \| Experimental \| `String` \| {2}\| CoSec mode\. \|/,
  );
  const zh = configurationPage('zh', metadata);
  assert.match(zh, /\| 键 \| 级别 \| 类型 \| 默认值 \| 说明 \|/);
  assert.match(
    zh,
    /\| `wow\.backend` \| 承诺 \| `String` \| `auto` \| Default backend\. \|/,
  );
  assert.match(
    zh,
    /\| `wow\.batch` \| 调优 \| `Integer` \| `16` \| Batch size\. \|/,
  );
  assert.match(
    zh,
    /\| `wow\.cosec\.mode` \| 实验性 \| `String` \| {2}\| CoSec mode\. \|/,
  );
});

test('the framework codes are read from the error catalog snapshot, with their retry and titles', () => {
  const snapshot = {
    retry: { attempts: 5, backoffMillis: 200, maxWaitSeconds: 5 },
    errors: [
      {
        name: 'A',
        code: 'wow.a',
        status: 401,
        retry: 'none',
        title: 'A title',
        description: 'Short.',
      },
      {
        name: 'B',
        code: 'wow.b',
        status: 503,
        retry: 'same-request',
        retryAfter: 1,
        title: 'B title',
      },
    ],
  };
  assert.deepEqual(frameworkErrors(snapshot), [
    {
      code: 'wow.a',
      status: 401,
      retry: 'none',
      title: 'A title',
      description: 'Short.',
    },
    {
      code: 'wow.b',
      status: 503,
      retry: 'same-request',
      title: 'B title',
      description: '',
    },
  ]);
});

test('the query codes, kebab-case as the source writes them, take the first sentence of their group’s comment', () => {
  const source = `object QueryErrorCodes {
    // Reading the body; Violation.path is the path.
    const val INVALID_JSON = "invalid-json"
    const val EMPTY_BODY = "empty-body"

    // Admission against the model. More.
    const val UNKNOWN_FIELD = "unknown-field"
    @ExperimentalWowApi
    const val METRIC_FILTER_SEARCH = "metric-filter-search"
    const val NOT_PROJECTABLE = "not-projectable"
}`;
  assert.deepEqual(queryErrorCodes(source), [
    { code: 'invalid-json', group: 'Reading the body.', experimental: false },
    { code: 'empty-body', group: 'Reading the body.', experimental: false },
    {
      code: 'unknown-field',
      group: 'Admission against the model.',
      experimental: false,
    },
    {
      code: 'metric-filter-search',
      group: 'Admission against the model.',
      experimental: true,
    },
    {
      code: 'not-projectable',
      group: 'Admission against the model.',
      experimental: false,
    },
  ]);
});

test('an annotation gives its summary, targets and parameters, multi-line defaults included', () => {
  const [annotation] = annotationsOf(`package a

/**
 * An aggregate root: the compiler binds it.
 *
 * \`\`\`kotlin
 * @AggregateRoot
 * \`\`\`
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.ANNOTATION_CLASS)
@MustBeDocumented
annotation class AggregateRoot(
    // The lifecycle commands.
    val lifecycle: Array<KClass<*>> = [
        DeleteAggregate::class,
        RestoreAggregate::class,
    ],
    val topic: String = "",
    val retry: Map<String, Int> = emptyMap(),
)
`);
  assert.deepEqual(annotation, {
    name: 'AggregateRoot',
    summary: 'An aggregate root: the compiler binds it.',
    targets: ['CLASS', 'ANNOTATION_CLASS'],
    parameters: [
      {
        name: 'lifecycle',
        type: 'Array<KClass<*>>',
        default: '[DeleteAggregate::class, RestoreAggregate::class]',
      },
      { name: 'topic', type: 'String', default: '""' },
      { name: 'retry', type: 'Map<String, Int>', default: 'emptyMap()' },
    ],
  });
  assert.deepEqual(
    annotationsOf('/** A marker. */\nannotation class Blocking\n')[0]
      .parameters,
    [],
  );
  assert.deepEqual(annotationsOf('class NotAnAnnotation'), []);
});

test('every annotation of a file is read, its parameters on one line or several, a vararg one included', () => {
  const annotations = annotationsOf(`package a

/** Former names. */
@Target(AnnotationTarget.CLASS)
annotation class Alias(
    vararg val value: String
)

/** A route. */
@Target(AnnotationTarget.FUNCTION)
annotation class ServiceRoute(
    val path: String,
)

/** A query parameter of a route. */
@Target(AnnotationTarget.VALUE_PARAMETER)
annotation class RouteQuery(val name: String = "")
`);
  assert.deepEqual(annotations, [
    {
      name: 'Alias',
      summary: 'Former names.',
      targets: ['CLASS'],
      parameters: [
        { name: 'value', type: 'String', vararg: true, default: undefined },
      ],
    },
    {
      name: 'ServiceRoute',
      summary: 'A route.',
      targets: ['FUNCTION'],
      parameters: [{ name: 'path', type: 'String', default: undefined }],
    },
    {
      name: 'RouteQuery',
      summary: 'A query parameter of a route.',
      targets: ['VALUE_PARAMETER'],
      parameters: [{ name: 'name', type: 'String', default: '""' }],
    },
  ]);
  const page = annotationsPage('en', [
    { file: 'Alias.kt', annotation: annotations[0] },
  ]);
  assert.match(page, /- Parameters: `vararg value: String`/);
});

test('an annotation the guide explains links its page, in each locale', () => {
  const annotations = ['ServiceRoute', 'Summary'].map(name => ({
    file: `${name}.kt`,
    annotation: { name, summary: 'A marker.', targets: [], parameters: [] },
  }));
  const en = annotationsPage('en', annotations);
  assert.match(
    en,
    /- Guide: \[Service Routes\]\(\.\.\/guide\/service-routes\)/,
  );
  assert.equal(en.match(/- Guide:/g).length, 1);
  assert.match(
    annotationsPage('zh', annotations),
    /- 指南: \[服务路由\]\(\.\.\/guide\/service-routes\)/,
  );
});

test('the committed reference pages are what their sources give', () => {
  for (const [path, text] of Object.entries(referencePages())) {
    assert.equal(
      readFileSync(new URL(`../../${path}`, import.meta.url), 'utf8'),
      text,
      `${path}: run pnpm docs:reference`,
    );
  }
});

test('a failed check names the pages, their sources and the command that fixes them', () => {
  assert.equal(
    staleMessage([
      'documentation/docs/en/reference/error-codes.md',
      'documentation/docs/zh/reference/error-codes.md',
    ]),
    [
      'The generated reference pages are not what their sources give:',
      '  documentation/docs/en/reference/error-codes.md',
      '  documentation/docs/zh/reference/error-codes.md',
      'They are generated from: api/manifest/src/main/kotlin/me/ahoo/wow/manifest/FrameworkErrors.kt, api/manifest/src/test/resources/framework-errors.json, api/query-api/src/main/kotlin/me/ahoo/wow/api/query/QueryErrorCodes.kt.',
      'Fix: run `pnpm docs:reference` (or `node .github/scripts/docs-reference.mjs --write`) and commit those pages',
      'with the change to their sources.',
      'Read what changed first: a line you did not mean is a defect to find, not a page to commit. Name the others in the description.',
    ].join('\n'),
  );
});

test('the published modules come from the build, in its order, with their directories and descriptions', () => {
  const files = {
    'build.gradle.kts': `val abiProjects = includedProjects(
    ":api", ":test-dsl",
)
val publishedLibraries = abiProjects + includedProjects(":migrate-data")
val artifactIds = mapOf("test-dsl" to "wow-test")`,
    'settings.gradle.kts': `project(":api").projectDir = file("api/api")
project(":test-dsl").projectDir = file("test/test-dsl")
project(":migrate-data").projectDir = file("migration/migrate-data")`,
    'api/api/build.gradle.kts':
      'description = "Wow API: what domain code imports, " +\n    "and the wire types"\n',
    'test/test-dsl/build.gradle.kts':
      'description = "Wow Test: the test DSL"\n',
    'migration/migrate-data/build.gradle.kts':
      '// A tool.\ndescription = "Wow data migration: imports 9.x"\n',
  };
  assert.deepEqual(
    publishedModules(path => files[path]),
    [
      {
        project: 'api',
        artifact: 'wow-api',
        dir: 'api/api',
        description: 'Wow API: what domain code imports, and the wire types',
      },
      {
        project: 'test-dsl',
        artifact: 'wow-test',
        dir: 'test/test-dsl',
        description: 'Wow Test: the test DSL',
      },
      {
        project: 'migrate-data',
        artifact: 'wow-migrate-data',
        dir: 'migration/migrate-data',
        description: 'Wow data migration: imports 9.x',
      },
    ],
  );
  assert.throws(
    () =>
      publishedModules(path =>
        path === 'settings.gradle.kts' ? '' : files[path],
      ),
    /no directory for :api/,
  );
});

test('the marked declarations are the public ones, members by their type, fun interfaces as interfaces', () => {
  const source = `package me.ahoo.wow.q

@WowSpi
interface Backend {
    @WowSpi
    fun run(): Int

    @OptIn(WowSpi::class)
    fun other(): Int
}

/** A port. */
@WowSpi
fun interface Listener {
    fun on()
}

@WowSpi
internal class Hidden {
    @WowSpi
    fun inner() = Unit
}

@WowSpi
inline fun <reified R : Any> Backend.rows(): R = TODO()

class Plain {
    @WowSpi
    override fun toString() = ""

    @WowSpi
    val size: Int = 0
}

class Notice @InternalWowApi constructor(
    /** A record of a port's, at the SPI's level. */
    @property:WowSpi
    val entry: Entry,
    @get:WowSpi
    val spec: Spec,
    val at: Long,
)

enum class Operator {
    EQ,

    /** Experimental with its filter. */
    @WowSpi
    EXPRESSION,
    NE,
}

internal enum class Hidden {
    @WowSpi
    SECRET,
}

@WowSpi
@InternalWowApi
fun internalPort() = Unit

@InternalWowApi
@WowSpi
class InternalOwner {
    @WowSpi
    fun nested() = Unit
}

@InternalWowApi
enum class InternalEnum {
    @WowSpi
    SECRET,
}

@WowSpi
class PublicWithInternalCtor @InternalWowApi constructor(val x: Int)
`;
  assert.deepEqual(markedDeclarations(source, 'WowSpi'), [
    { name: 'me.ahoo.wow.q.Backend', kind: 'interface' },
    { name: 'me.ahoo.wow.q.Backend.run', kind: 'fun' },
    { name: 'me.ahoo.wow.q.Listener', kind: 'interface' },
    { name: 'me.ahoo.wow.q.rows', kind: 'fun' },
    { name: 'me.ahoo.wow.q.Plain.size', kind: 'val' },
    { name: 'me.ahoo.wow.q.Notice.entry', kind: 'val' },
    { name: 'me.ahoo.wow.q.Notice.spec', kind: 'val' },
    { name: 'me.ahoo.wow.q.Operator.EXPRESSION', kind: 'enum entry' },
    { name: 'me.ahoo.wow.q.PublicWithInternalCtor', kind: 'class' },
  ]);
});

test('the Manifest outline follows the writer: nested objects, arrays of written types, optional keys', () => {
  const source = `object ManifestTree {
    private const val DEFS = "\\$defs"

    fun write(manifest: Manifest): Map<String, Any?> = obj(
        "format" to manifest.format,
        "service" to manifest.service?.let { obj("name" to it.name, "version" to it.version) },
        "contexts" to manifest.contexts.map(::writeContext),
        DEFS to manifest.defs,
    )

    private fun writeContext(context: ContextManifest): Map<String, Any?> = obj(
        "name" to context.name,
        "published" to context.published.map {
            obj("aggregate" to it.aggregate, "includeState" to it.includeState)
        },
        // Written only when raised ("quoted" in a comment).
        "revision" to context.revision.takeIf { it != 1 },
    )

    /** A JSON object of the non-null [entries], in their order. */
    private fun obj(vararg entries: Pair<String, Any?>): Map<String, Any?> = TODO()
}`;
  assert.deepEqual(manifestObjects(source), [
    {
      name: 'Manifest',
      entries: [
        { key: 'format', kind: 'value', optional: false },
        {
          key: 'service',
          kind: 'object',
          optional: true,
          entries: [
            { key: 'name', kind: 'value', optional: false },
            { key: 'version', kind: 'value', optional: false },
          ],
        },
        { key: 'contexts', kind: 'array', ref: 'Context', optional: false },
        { key: '$defs', kind: 'value', optional: false },
      ],
    },
    {
      name: 'Context',
      entries: [
        { key: 'name', kind: 'value', optional: false },
        {
          key: 'published',
          kind: 'objects',
          optional: false,
          entries: [
            { key: 'aggregate', kind: 'value', optional: false },
            { key: 'includeState', kind: 'value', optional: false },
          ],
        },
        { key: 'revision', kind: 'value', optional: true },
      ],
    },
  ]);
});

test('a configuration type reads as the operator writes it: a host properties class as the group it binds', () => {
  assert.equal(
    javaType(
      'java.util.Map<java.lang.String,me.ahoo.wow.spring.boot.store.StoreProperties>',
    ),
    'Map<String,Store>',
  );
  assert.equal(
    javaType('me.ahoo.wow.spring.boot.WowProperties$Switch'),
    'Switch',
  );
  // Spring's data size, as an operator writes one: `64MB` (#6854).
  assert.equal(javaType('org.springframework.util.unit.DataSize'), 'DataSize');
  assert.equal(
    javaType('me.ahoo.wow.spring.boot.http.PeerTargetProperties$Contract'),
    'Contract',
  );
  // A nested class of a properties class, and a type outside the host, keep their own names.
  assert.equal(
    javaType('me.ahoo.wow.spring.boot.query.QueryProperties$Budget'),
    'Budget',
  );
  assert.equal(
    javaType('me.ahoo.wow.runtime.wait.UnknownContexts'),
    'UnknownContexts',
  );
  assert.equal(javaType('java.time.Duration'), 'Duration');
});

test('configuration key ordering is deterministic under non-English locales such as Czech (#9214)', () => {
  const script = fileURLToPath(
    new URL('./docs-reference.mjs', import.meta.url),
  );
  const output = execFileSync(process.execPath, [script], {
    env: { ...process.env, LC_ALL: 'cs_CZ.UTF-8', LANG: 'cs_CZ.UTF-8' },
    encoding: 'utf8',
  });
  assert.match(output, /up to date/);

  const groups = configurationGroups({
    groups: [
      { name: 'wow', type: 'W' },
      { name: 'wow.service', type: 'W$S' },
      { name: 'wow.schedules', type: 'W$Sch' },
    ],
    properties: [
      { name: 'wow.service', sourceType: 'W' },
      { name: 'wow.schedules', sourceType: 'W' },
      { name: 'wow.service.name', sourceType: 'W$S' },
      { name: 'wow.schedules.enabled', sourceType: 'W$Sch' },
    ],
  });
  assert.deepEqual(
    groups.map(group => [group.name, group.properties.map(p => p.name)]),
    [
      ['wow', ['wow.schedules', 'wow.service']],
      ['wow.schedules', ['wow.schedules.enabled']],
      ['wow.service', ['wow.service.name']],
    ],
  );
});

test('markedDeclarations reads declarations and enum entries on the same line as their marker (#9984)', () => {
  const source = `package me.ahoo.wow.inline

@WowSpi interface InlineSpi
interface UnmarkedAfterInterface

@WowSpi val inlineVal: Int = 0
val unmarkedVal: Int = 1

class InlineNotice(
    @property:WowSpi val entry: Entry,
    val plain: Long,
)

@WowSpi @InternalWowApi fun inlineBoth() = Unit
fun unmarkedAfterBoth() = Unit

@InternalWowApi class InlineSecret {
    @WowSpi fun inner() = Unit
}
class PublicAfterSecret {
    @WowSpi fun visible() = Unit
}

enum class InlineEnum {
    @WowSpi FIRST,
    SECOND,
}

@OptIn(WowSpi::class) @WowSpi fun optInAndMarked() = Unit
`;
  assert.deepEqual(markedDeclarations(source, 'WowSpi'), [
    { name: 'me.ahoo.wow.inline.InlineSpi', kind: 'interface' },
    { name: 'me.ahoo.wow.inline.inlineVal', kind: 'val' },
    { name: 'me.ahoo.wow.inline.InlineNotice.entry', kind: 'val' },
    { name: 'me.ahoo.wow.inline.PublicAfterSecret.visible', kind: 'fun' },
    { name: 'me.ahoo.wow.inline.InlineEnum.FIRST', kind: 'enum entry' },
    { name: 'me.ahoo.wow.inline.optInAndMarked', kind: 'fun' },
  ]);
});
