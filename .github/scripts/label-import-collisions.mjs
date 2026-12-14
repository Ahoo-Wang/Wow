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

import { readdirSync, readFileSync } from 'node:fs';
import { join, relative } from 'node:path';

/**
 * Recursively lists every `.js` and `.mjs` file under `dir`, sorted
 * lexicographically by POSIX relative path for deterministic diagnostics.
 */
export function listJsFiles(dir) {
  const files = [];
  const walk = current => {
    for (const entry of readdirSync(current, { withFileTypes: true })) {
      const fullPath = join(current, entry.name);
      if (entry.isDirectory()) walk(fullPath);
      else if (entry.isFile() && /\.(?:m?js)$/.test(entry.name))
        files.push(fullPath);
    }
  };
  walk(dir);
  return files.sort((a, b) =>
    relative(dir, a)
      .replaceAll('\\', '/')
      .localeCompare(relative(dir, b).replaceAll('\\', '/')),
  );
}

/**
 * Finds every `LabeledStatement`, `BreakStatement` label, and
 * `ContinueStatement` label in `sourceText` whose identifier collides with a
 * top-level ES `import` binding in the same module.
 *
 * Vite 7's `ssrTransform` (used by Vite 7 SSR and Vitest `server.deps.inline`)
 * rewrites occurrences of top-level import identifiers — including statement
 * labels of the same name (`e: { ... break e; }` → `__vite_ssr_import_0__.c: {`),
 * causing `SyntaxError: Unexpected token ':'` (#9475).
 *
 * Accepts the `typescript` compiler module as `ts` so this module carries no
 * top-level npm imports and can be imported by CI script checks before
 * `pnpm install`.
 */
export function labelImportCollisions(sourceText, filePath, ts) {
  const sourceFile = ts.createSourceFile(
    filePath,
    sourceText,
    ts.ScriptTarget.Latest,
    true,
    ts.ScriptKind.JS,
  );
  const topLevelImports = new Set();
  for (const statement of sourceFile.statements) {
    if (!ts.isImportDeclaration(statement)) continue;
    const { importClause } = statement;
    if (!importClause || importClause.isTypeOnly) continue;
    if (importClause.name) topLevelImports.add(importClause.name.text);
    const { namedBindings } = importClause;
    if (!namedBindings) continue;
    if (ts.isNamespaceImport(namedBindings)) {
      topLevelImports.add(namedBindings.name.text);
    } else if (ts.isNamedImports(namedBindings)) {
      for (const element of namedBindings.elements) {
        if (!element.isTypeOnly) topLevelImports.add(element.name.text);
      }
    }
  }
  if (topLevelImports.size === 0) return [];

  const collisions = [];
  const record = (kind, labelNode) => {
    const label = labelNode.text;
    if (!topLevelImports.has(label)) return;
    const { line, character } = sourceFile.getLineAndCharacterOfPosition(
      labelNode.getStart(sourceFile),
    );
    collisions.push({
      file: filePath,
      line: line + 1,
      column: character + 1,
      kind,
      label,
    });
  };

  const visit = node => {
    if (ts.isLabeledStatement(node)) record('LabeledStatement', node.label);
    else if (ts.isBreakStatement(node) && node.label)
      record('BreakStatement', node.label);
    else if (ts.isContinueStatement(node) && node.label)
      record('ContinueStatement', node.label);
    ts.forEachChild(node, visit);
  };
  visit(sourceFile);
  return collisions;
}

/**
 * Scans every `.js` and `.mjs` file under `distDir` for label-vs-import
 * collisions, returning the number of scanned JS files and every collision
 * found (with POSIX paths relative to `distDir`).
 */
export function distLabelImportCollisions(distDir, ts) {
  const files = listJsFiles(distDir);
  const collisions = [];
  for (const fullPath of files) {
    const relPath = relative(distDir, fullPath).replaceAll('\\', '/');
    const sourceText = readFileSync(fullPath, 'utf8');
    collisions.push(...labelImportCollisions(sourceText, relPath, ts));
  }
  return { scannedFiles: files.length, collisions };
}

/** Formats collisions into concise, actionable diagnostic lines. */
export function formatLabelImportCollisions(collisions, prefix = '') {
  return collisions.map(
    ({ file, line, column, kind, label }) =>
      `${prefix}${file}:${line}:${column}: ${kind} label "${label}" collides with top-level import binding "${label}"`,
  );
}
