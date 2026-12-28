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
import { join } from 'node:path';
import ts from 'typescript';
import { describe, expect, it } from 'vitest';

const SRC = join(import.meta.dirname, '..', 'src');

function filesIn(subdir: string): string[] {
  const dir = join(SRC, subdir);
  return readdirSync(dir)
    .filter(name => /\.tsx?$/.test(name))
    .map(name => join(dir, name));
}

function runtimeImportsOf(file: string): string[] {
  const source = ts.createSourceFile(
    file,
    readFileSync(file, 'utf8'),
    ts.ScriptTarget.Latest,
    true,
  );
  const found: string[] = [];
  for (const stmt of source.statements) {
    if (
      ts.isImportDeclaration(stmt) &&
      ts.isStringLiteral(stmt.moduleSpecifier)
    ) {
      if (stmt.importClause?.isTypeOnly) continue;
      if (
        stmt.importClause?.namedBindings &&
        ts.isNamedImports(stmt.importClause.namedBindings) &&
        stmt.importClause.namedBindings.elements.every(el => el.isTypeOnly)
      ) {
        continue;
      }
      found.push(stmt.moduleSpecifier.text);
    } else if (
      ts.isExportDeclaration(stmt) &&
      stmt.moduleSpecifier &&
      ts.isStringLiteral(stmt.moduleSpecifier)
    ) {
      if (stmt.isTypeOnly) continue;
      if (
        stmt.exportClause &&
        ts.isNamedExports(stmt.exportClause) &&
        stmt.exportClause.elements.every(el => el.isTypeOnly)
      ) {
        continue;
      }
      found.push(stmt.moduleSpecifier.text);
    }
  }
  return found;
}

describe('@ahoo-wang/wow-ai-tools entry isolation', () => {
  it('keeps src/core free of all external runtime imports', () => {
    const violations = filesIn('core').flatMap(file =>
      runtimeImportsOf(file)
        .filter(spec => !spec.startsWith('.'))
        .map(spec => `${file} -> ${spec}`),
    );
    expect(violations).toEqual([]);
  });

  it('keeps src/client free of react, wow-view-engine, and mdast-util-from-markdown', () => {
    const violations = filesIn('client').flatMap(file =>
      runtimeImportsOf(file)
        .filter(
          spec =>
            spec === 'react' ||
            spec.startsWith('@ahoo-wang/wow-view-engine') ||
            spec === 'mdast-util-from-markdown' ||
            spec.startsWith('../registry/') ||
            spec.startsWith('../view/'),
        )
        .map(spec => `${file} -> ${spec}`),
    );
    expect(violations).toEqual([]);
  });

  it('keeps src/registry free of wow-client, mdast-util-from-markdown, view tool builders, and all of wow-view-engine but its surface host', () => {
    const violations = filesIn('registry').flatMap(file =>
      runtimeImportsOf(file)
        .filter(
          spec =>
            spec.startsWith('@ahoo-wang/wow-client') ||
            (spec.startsWith('@ahoo-wang/wow-view-engine') &&
              spec !== '@ahoo-wang/wow-view-engine/react/surface-host') ||
            spec === 'mdast-util-from-markdown' ||
            spec.startsWith('../client/') ||
            spec.startsWith('../view/'),
        )
        .map(spec => `${file} -> ${spec}`),
    );
    expect(violations).toEqual([]);
  });

  it('keeps src/view free of react and @ahoo-wang/wow-view-engine/ui', () => {
    const violations = filesIn('view').flatMap(file =>
      runtimeImportsOf(file)
        .filter(
          spec =>
            spec === 'react' ||
            spec.startsWith('@ahoo-wang/wow-view-engine/ui'),
        )
        .map(spec => `${file} -> ${spec}`),
    );
    expect(violations).toEqual([]);
  });

  it('routes all view tools through canonical withholding predicates instead of direct isSensitiveFieldDefinition calls', () => {
    const allowed = new Set([
      'redact.ts',
      'lookupModes.ts',
      'withheldConditions.ts',
    ]);
    const violations = filesIn('view')
      .filter(file => !allowed.has(file.split('/').pop() ?? ''))
      .filter(file =>
        /\bisSensitiveFieldDefinition\b/.test(readFileSync(file, 'utf8')),
      );
    expect(violations).toEqual([]);
  });

  it('reads a registered definition in force, never as declared, which lacks what only its source marks', () => {
    const violations = filesIn('view').filter(file =>
      /\bdefinitions\s*\.get\(/.test(readFileSync(file, 'utf8')),
    );
    expect(violations).toEqual([]);
  });

  it('routes all confirmed write tools through defineConfirmedTool instead of direct ConfirmationSnapshotStore instantiation', () => {
    const allFiles = ['core', 'client', 'registry', 'view'].flatMap(filesIn);
    const violations = allFiles
      .filter(file => !file.endsWith('/core/confirmedTool.ts'))
      .filter(file =>
        /\bnew\s+ConfirmationSnapshotStore\b/.test(readFileSync(file, 'utf8')),
      );
    expect(violations).toEqual([]);
  });
});
