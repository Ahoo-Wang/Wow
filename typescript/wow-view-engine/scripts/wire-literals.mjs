/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { execFileSync } from 'node:child_process';
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

/**
 * Where Wow's wire values may be spelled out, and where they may not (D353 ⑥):
 * the engine's source, its tests and its stories read each value off
 * wow-client's tables, so when Wow respells them (D352) they change in
 * wow-client alone. `test/architecture.test.ts` holds the source and the
 * tests to it, and the stories' own suite holds them.
 *
 * Wow spells its values in lower-kebab (D352b), the words the engine uses
 * for its own things too: 'day', 'in', 'numeric'. A literal is therefore
 * judged by the type it is checked against, not by its spelling: it is a
 * wire value when that type admits every value of the Wow table that holds
 * it — an `AggregationDateUnit` slot, a `Record` keyed by
 * `AggregationFunction`. The engine's own narrower vocabularies
 * (`RelativeDateUnit`, the filter tree's `and`/`or`/`nor`) and plain strings
 * are its words. A value written where only `string` is asked is not seen;
 * the types are what carry the protocol.
 */

/** A test that is about the spelling itself carries this, with its reason. */
export const WIRE_SPELLING_MARKER = 'wire spelling (D352b)';

const WOW_CLIENT = resolve(
  dirname(fileURLToPath(import.meta.url)),
  '../../wow-client/src',
);
const WOW_DSL = join(WOW_CLIENT, 'dsl');
/** The command protocol's tables: a result's status, its hop, its function. */
const WOW_WIRE = join(WOW_CLIENT, 'wire.ts');

function sources(directory) {
  return readdirSync(directory).flatMap(name => {
    const path = join(directory, name);
    if (statSync(path).isDirectory()) return sources(path);
    return /\.tsx?$/.test(name) && !/\.(test|d)\./.test(name) ? [path] : [];
  });
}

/** A TypeScript or TSX file, parsed with its parents set. */
function parseSource(path) {
  return ts.createSourceFile(
    path,
    readFileSync(path, 'utf8'),
    ts.ScriptTarget.Latest,
    true,
    path.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.TS,
  );
}

/**
 * The vocabularies of Wow's protocol, each the values of one frozen or
 * `as const` `{ NAME: 'value' }` table, or of one enum: the query
 * protocol's in the wow-client DSL sources, and the command result's in its
 * wire types.
 */
export function wireVocabularies(dsl = WOW_DSL) {
  const vocabularies = [];
  for (const path of [...sources(dsl), WOW_WIRE]) {
    const visit = node => {
      if (ts.isEnumDeclaration(node)) {
        const values = node.members
          .map(member => member.initializer)
          .filter(value => value && ts.isStringLiteral(value))
          .map(value => value.text);
        if (values.length) vocabularies.push(new Set(values));
      } else if (
        (ts.isCallExpression(node) &&
          node.expression.getText() === 'Object.freeze') ||
        (ts.isVariableDeclaration(node) &&
          node.initializer &&
          ts.isAsExpression(node.initializer) &&
          node.initializer.type.getText() === 'const')
      ) {
        let argument = ts.isCallExpression(node)
          ? node.arguments[0]
          : node.initializer;
        while (argument && ts.isAsExpression(argument))
          argument = argument.expression;
        if (argument && ts.isObjectLiteralExpression(argument)) {
          const values = argument.properties
            .filter(
              property =>
                ts.isPropertyAssignment(property) &&
                ts.isStringLiteral(property.initializer),
            )
            .map(property => property.initializer.text);
          if (values.length) vocabularies.push(new Set(values));
        }
      }
      ts.forEachChild(node, visit);
    };
    visit(parseSource(path));
  }
  return vocabularies;
}

/**
 * Third-party packages whose generic signatures (`useState<T>`, `expect<T>`)
 * can carry a Wow wire vocabulary as a contextual type, beside local workspace
 * files and `@ahoo-wang/*`. Other `node_modules` packages (UI kits, chart
 * libraries, date/query helpers) never declare or re-export Wow wire tables;
 * omitting their declaration trees keeps the scan fast on loaded machines
 * without changing which wire literals are found (#10823).
 */
const WIRE_SCAN_PACKAGES = new Set([
  '@ahoo-wang/wow-client',
  'react',
  'vitest',
  '@vitest/expect',
  '@vitest/spy',
  '@vitest/runner',
  '@vitest/utils',
]);

function keepWireModule(specifier) {
  if (
    specifier.startsWith('.') ||
    specifier.startsWith('/') ||
    specifier.startsWith('#') ||
    specifier.startsWith('@ahoo-wang/')
  )
    return true;
  const parts = specifier.split('/');
  const pkg = specifier.startsWith('@') ? `${parts[0]}/${parts[1]}` : parts[0];
  return WIRE_SCAN_PACKAGES.has(pkg);
}

/**
 * The program of a tsconfig, type-checked as its own build checks it: over
 * [roots] when given (the files a scan reads, which pull in what they
 * import), else over the tsconfig's own files.
 */
export function wireProgram(tsconfig, roots) {
  const parsed = ts.getParsedCommandLineOfConfigFile(
    tsconfig,
    {},
    { ...ts.sys, onUnRecoverableConfigFileDiagnostic: () => {} },
  );
  return ts.createProgram({
    rootNames: roots ?? parsed.fileNames,
    options: {
      ...parsed.options,
      noEmit: true,
      skipLibCheck: true,
      composite: false,
      incremental: false,
    },
  });
}

function wireScanProgram(tsconfig, roots) {
  const parsed = ts.getParsedCommandLineOfConfigFile(
    tsconfig,
    {},
    { ...ts.sys, onUnRecoverableConfigFileDiagnostic: () => {} },
  );
  const options = {
    ...parsed.options,
    noEmit: true,
    skipLibCheck: true,
    composite: false,
    incremental: false,
    types: [],
  };
  const host = ts.createCompilerHost(options);
  const moduleCache = ts.createModuleResolutionCache(
    dirname(tsconfig),
    fileName => fileName,
    options,
  );
  host.resolveModuleNameLiterals = (literals, containingFile) =>
    literals.map(literal => {
      if (!keepWireModule(literal.text)) return { resolvedModule: undefined };
      return ts.resolveModuleName(
        literal.text,
        containingFile,
        options,
        host,
        moduleCache,
      );
    });
  return ts.createProgram({
    rootNames: roots ?? parsed.fileNames,
    options,
    host,
  });
}

function escapeRegExp(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function createScanContext(vocabularies) {
  const wire = new Set(vocabularies.flatMap(vocabulary => [...vocabulary]));
  const alternation = [...wire].map(escapeRegExp).join('|');
  // A file that contains no wire word in a string/template literal or property
  // key (and no unicode/hex escape that could spell one) cannot hold a wire
  // literal (#10823).
  const candidatePattern = new RegExp(
    `['"\`](?:${alternation})['"\`]|\\b(?:${alternation})\\s*:|\\\\[ux]`,
  );
  const vocabsByValue = new Map();
  for (const vocabulary of vocabularies) {
    for (const value of vocabulary) {
      let list = vocabsByValue.get(value);
      if (!list) {
        list = [];
        vocabsByValue.set(value, list);
      }
      list.push(vocabulary);
    }
  }
  return {
    vocabularies,
    wire,
    candidatePattern,
    vocabsByValue,
    admittedCache: new Map(),
    keysCache: new Map(),
    tablesCache: new Map(),
  };
}

/**
 * The wire literals of each scope of [request] — `{ tsconfig, scopes: {
 * name: { files, honourMarker } } }` — over one program of all their files,
 * by scope name.
 */
export function scanWireLiterals({ tsconfig, scopes }) {
  const vocabularies = wireVocabularies();
  const context = createScanContext(vocabularies);
  const candidateScopes = Object.fromEntries(
    Object.entries(scopes).map(([name, scope]) => [
      name,
      {
        ...scope,
        files: scope.files.filter(path =>
          context.candidatePattern.test(readFileSync(path, 'utf8')),
        ),
      },
    ]),
  );
  const roots = [
    ...new Set(Object.values(candidateScopes).flatMap(scope => scope.files)),
  ];
  if (roots.length === 0)
    return Object.fromEntries(Object.keys(scopes).map(name => [name, []]));
  const program = wireScanProgram(tsconfig, roots);
  return Object.fromEntries(
    Object.entries(candidateScopes).map(
      ([name, { files, honourMarker = false }]) => [
        name,
        files.flatMap(path =>
          wireLiterals(program, path, vocabularies, {
            honourMarker,
            context,
          }).map(found => ({ path, ...found })),
        ),
      ],
    ),
  );
}

const SELF = fileURLToPath(import.meta.url);

/**
 * [scanWireLiterals] in a Node process of its own. Type-checking the engine
 * is seconds of compiler work, and a test run's coverage instruments every
 * function it executes — the compiler's too — which made the scan ten times
 * slower on CI; the child process is not instrumented.
 */
export function scanWireLiteralsApart(request) {
  return JSON.parse(
    execFileSync(process.execPath, [SELF], {
      input: JSON.stringify(request),
      encoding: 'utf8',
      maxBuffer: 64 * 1024 * 1024,
    }),
  );
}

/** Whether the marker sits on the node's line or leads a node holding it. */
function marked(file, node) {
  const text = file.text;
  const pos = node.getStart(file);
  const lineStart = text.lastIndexOf('\n', pos - 1) + 1;
  const lineEnd = text.indexOf('\n', pos);
  if (
    text
      .slice(lineStart, lineEnd === -1 ? text.length : lineEnd)
      .includes(WIRE_SPELLING_MARKER)
  )
    return true;
  for (let current = node; current; current = current.parent) {
    const comments = ts.getLeadingCommentRanges(text, current.getFullStart());
    if (
      comments?.some(({ pos, end }) =>
        text.slice(pos, end).includes(WIRE_SPELLING_MARKER),
      )
    )
      return true;
    if (ts.isSourceFile(current)) return false;
  }
  return false;
}

/** The string literals a type admits, as values. */
function admitted(type, cache) {
  if (!type) return new Set();
  const cached = cache?.get(type);
  if (cached) return cached;
  const members = type.isUnion() ? type.types : [type];
  const values = new Set();
  for (const member of members)
    if (member.isStringLiteral()) values.add(member.value);
  cache?.set(type, values);
  return values;
}

const EQUALITY = new Set([
  ts.SyntaxKind.EqualsEqualsEqualsToken,
  ts.SyntaxKind.ExclamationEqualsEqualsToken,
  ts.SyntaxKind.EqualsEqualsToken,
  ts.SyntaxKind.ExclamationEqualsToken,
]);

/**
 * The type an expression is declared with, before any narrowing: a `switch`
 * past an `if` that returned on two units still asks a unit.
 */
function declaredType(checker, expression) {
  const symbol = checker.getSymbolAtLocation(
    ts.isPropertyAccessExpression(expression) ? expression.name : expression,
  );
  return symbol?.valueDeclaration
    ? checker.getTypeOfSymbolAtLocation(symbol, symbol.valueDeclaration)
    : checker.getTypeAtLocation(expression);
}

/**
 * The values the slot of a string literal admits: what it is compared with,
 * the `switch` it is a case of, or the type it is written to.
 */
function slotValues(checker, node, context) {
  const parent = node.parent;
  if (ts.isBinaryExpression(parent) && EQUALITY.has(parent.operatorToken.kind))
    return admitted(
      declaredType(checker, parent.left === node ? parent.right : parent.left),
      context.admittedCache,
    );
  if (ts.isCaseClause(parent) && parent.expression === node)
    return admitted(
      declaredType(checker, parent.parent.parent.expression),
      context.admittedCache,
    );
  if (
    ts.isElementAccessExpression(parent) &&
    parent.argumentExpression === node
  )
    return keys(
      checker,
      checker.getTypeAtLocation(parent.expression),
      context.keysCache,
    );
  const contextual = admitted(
    checker.getContextualType(node),
    context.admittedCache,
  );
  if (
    ts.isPropertyAssignment(parent) &&
    parent.initializer === node &&
    ts.isObjectLiteralExpression(parent.parent)
  ) {
    // A discriminated union narrows `{ type: 'terms' }` to its variant, typed
    // `typeof AggregationGroupType.TERMS`: the declaration still names the
    // table, and the slot is the table's.
    const object = checker.getContextualType(parent.parent);
    const property =
      object &&
      checker.getPropertyOfType(
        checker.getNonNullableType(object),
        parent.name.getText(),
      );
    let values = contextual;
    for (const declaration of property?.declarations ?? [])
      if (declaration.type) {
        const extra = tablesNamed(
          checker,
          declaration.type,
          context.tablesCache,
        );
        if (extra.size > 0) {
          if (values === contextual) values = new Set(contextual);
          for (const value of extra) values.add(value);
        }
      }
    return values;
  }
  return contextual;
}

/**
 * The values of every wow-client table a type node names, or a member of:
 * `typeof AggregationGroupType.TERMS` names `AggregationGroupType`, whose
 * values are its properties' string literals, read off its type (a
 * declaration file writes the table as a type, not as its object).
 */
function tablesNamed(checker, typeNode, cache) {
  const cached = cache?.get(typeNode);
  if (cached) return cached;
  const values = new Set();
  const visit = node => {
    if (ts.isIdentifier(node)) {
      let symbol = checker.getSymbolAtLocation(node);
      if (symbol && symbol.flags & ts.SymbolFlags.Alias)
        symbol = checker.getAliasedSymbol(symbol);
      const declaration = symbol?.valueDeclaration;
      if (
        declaration &&
        ts.isVariableDeclaration(declaration) &&
        /wow-client/.test(declaration.getSourceFile().fileName)
      ) {
        const table = checker
          .getPropertiesOfType(checker.getTypeOfSymbol(symbol))
          .map(property => checker.getTypeOfSymbol(property));
        if (table.length && table.every(type => type.isStringLiteral()))
          for (const type of table) values.add(type.value);
      }
    }
    ts.forEachChild(node, visit);
  };
  visit(typeNode);
  cache?.set(typeNode, values);
  return values;
}

/**
 * The keys a mapped type admits, `Record<K, V>`'s `K`: the properties no
 * declaration names one by one. An interface that happens to declare a
 * `day` and an `hour` (`Intl.DateTimeFormatOptions`) is not keyed by a
 * vocabulary.
 */
function keys(checker, type, cache) {
  if (!type) return new Set();
  const cached = cache?.get(type);
  if (cached) return cached;
  const result = new Set(
    checker
      .getPropertiesOfType(checker.getNonNullableType(type))
      .filter(property =>
        (property.declarations ?? []).every(ts.isMappedTypeNode),
      )
      .map(property => property.name),
  );
  cache?.set(type, result);
  return result;
}

/**
 * The string literals of a file, and the property names of its object
 * literals, that are a Wow wire value by the type they are checked against;
 * import specifiers and test titles are left out. With `honourMarker`, so
 * are those {@link WIRE_SPELLING_MARKER} covers.
 */
export function wireLiterals(
  program,
  path,
  vocabularies,
  { honourMarker = false, context: shared } = {},
) {
  const file = program.getSourceFile(path);
  if (!file) throw new Error(`${path} is not in the program`);
  const context = shared ?? createScanContext(vocabularies);
  if (!context.candidatePattern.test(file.text)) return [];
  const checker = program.getTypeChecker();
  const found = [];
  const { wire, vocabsByValue } = context;
  // A Wow slot is a union of Wow's vocabularies, each admitted whole: a
  // calendar's `year`…`second` holds `DateDiffUnit` whole, but `year` and
  // `month` only as part of `AggregationDateUnit`, and dayjs's units admit
  // 'millisecond' besides.
  const isWire = (value, admits) => {
    if (admits.size === 0 || !vocabsByValue.has(value)) return false;
    const whole = vocabularies.filter(vocabulary => {
      if (vocabulary.size > admits.size) return false;
      for (const member of vocabulary) if (!admits.has(member)) return false;
      return true;
    });
    if (!whole.some(vocabulary => vocabulary.has(value))) return false;
    for (const member of admits)
      if (!whole.some(vocabulary => vocabulary.has(member))) return false;
    return true;
  };
  const note = (node, value, slot) => {
    if (honourMarker && marked(file, node)) return;
    if (!isWire(value, slot())) return;
    found.push({
      value,
      line: file.getLineAndCharacterOfPosition(node.getStart(file)).line + 1,
    });
  };
  const objectKeys = new Map();
  const objectKeysOf = objectLiteral => {
    let result = objectKeys.get(objectLiteral);
    if (!result) {
      result = keys(
        checker,
        checker.getContextualType(objectLiteral),
        context.keysCache,
      );
      objectKeys.set(objectLiteral, result);
    }
    return result;
  };
  const visit = node => {
    if (
      ts.isImportDeclaration(node) ||
      ts.isExportDeclaration(node) ||
      ts.isImportTypeNode(node)
    )
      return;
    if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
      if (wire.has(node.text)) {
        const call = node.parent;
        const title =
          ts.isCallExpression(call) &&
          call.arguments[0] === node &&
          /^(describe|it|test)\b/.test(call.expression.getText(file));
        if (!title)
          note(node, node.text, () => slotValues(checker, node, context));
      }
    } else if (
      ts.isPropertyAssignment(node) &&
      (ts.isIdentifier(node.name) || ts.isStringLiteral(node.name)) &&
      ts.isObjectLiteralExpression(node.parent) &&
      wire.has(node.name.text)
    )
      note(node.name, node.name.text, () => objectKeysOf(node.parent));
    ts.forEachChild(node, visit);
  };
  visit(file);
  return found;
}

// Run as a script: the scan of the request on stdin, as JSON on stdout.
if (process.argv[1] && resolve(process.argv[1]) === SELF)
  process.stdout.write(
    JSON.stringify(scanWireLiterals(JSON.parse(readFileSync(0, 'utf8')))),
  );
