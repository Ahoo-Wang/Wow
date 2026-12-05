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

import { join, relative } from 'node:path';
import ts from 'typescript';
import { describe, expect, it } from 'vitest';
import { wireProgram } from '../scripts/wire-literals.mjs';

/**
 * A funnel stage or a waterfall step that nothing measured keeps a 0 in
 * `value` (#7900): the member is a number, and a frozen API cannot widen
 * it. So `value` is read in one place each — `stageValue`, `stepValue`,
 * which give no number for a stage or a step flagged `unmeasured` — and
 * nowhere else in the package: a reader that took `value` itself would
 * draw, sum or say the placeholder as a measurement. The compiler cannot
 * hold that line, so this does, with the compiler's own types: every read
 * of `value` off a value of either type, by a property, an element access
 * or a destructuring, wherever it is in `src`.
 */

const ROOT = join(import.meta.dirname, '..');

/** The types whose `value` may be a placeholder, by the file declaring each. */
const GUARDED: Readonly<Record<string, string>> = {
  FunnelStage: 'src/analysis/funnel.ts',
  WaterfallStep: 'src/analysis/waterfall.ts',
};

/** The one reader of each, where it may read `value` itself. */
const ACCESSORS: ReadonlySet<string> = new Set(['stageValue', 'stepValue']);

/** Whether `type`, or a member of its union, is one of the guarded types. */
function guarded(type: ts.Type): boolean {
  if (type.isUnion()) return type.types.some(guarded);
  const symbol = type.getSymbol() ?? type.aliasSymbol;
  if (!symbol) return false;
  const file = GUARDED[symbol.getName()];
  return (
    file !== undefined &&
    (symbol.getDeclarations() ?? []).some(
      declaration =>
        relative(ROOT, declaration.getSourceFile().fileName) === file,
    )
  );
}

/** The function `node` is written in, by name, if it has one. */
function enclosingName(node: ts.Node): string | undefined {
  for (let at: ts.Node | undefined = node.parent; at; at = at.parent)
    if (ts.isFunctionDeclaration(at)) return at.name?.text;
  return undefined;
}

/** Every read of `value` off a guarded type outside its accessor. */
function placeholderReads(
  program: ts.Program,
  files: readonly string[],
): string[] {
  const checker = program.getTypeChecker();
  const found: string[] = [];
  const report = (node: ts.Node) => {
    const name = enclosingName(node);
    if (name !== undefined && ACCESSORS.has(name)) return;
    const file = node.getSourceFile();
    const { line } = file.getLineAndCharacterOfPosition(node.getStart());
    found.push(`${relative(ROOT, file.fileName)}:${line + 1}`);
  };
  const visit = (node: ts.Node) => {
    if (
      ts.isPropertyAccessExpression(node) &&
      node.name.text === 'value' &&
      guarded(checker.getTypeAtLocation(node.expression))
    )
      report(node);
    else if (
      ts.isElementAccessExpression(node) &&
      ts.isStringLiteralLike(node.argumentExpression) &&
      node.argumentExpression.text === 'value' &&
      guarded(checker.getTypeAtLocation(node.expression))
    )
      report(node);
    else if (
      ts.isBindingElement(node) &&
      ts.isObjectBindingPattern(node.parent) &&
      (node.propertyName ?? node.name).getText() === 'value' &&
      guarded(checker.getTypeAtLocation(node.parent))
    )
      report(node);
    ts.forEachChild(node, visit);
  };
  for (const path of files) {
    const file = program.getSourceFile(path);
    if (file) visit(file);
  }
  return found;
}

describe('a placeholder value', () => {
  it('is read only by its accessor, anywhere in the package', () => {
    const program = wireProgram(join(ROOT, 'tsconfig.json'));
    const files = program
      .getRootFileNames()
      .filter(path => relative(ROOT, path).startsWith('src'));
    expect(files.length).toBeGreaterThan(100);
    expect(placeholderReads(program, files)).toEqual([]);
  }, 120_000);

  /** The scan finds what it is for: each way of reading, and not the rest. */
  it('finds a read by a property, an element or a destructuring', () => {
    const probe = join(ROOT, 'src', '__measured_probe__.ts');
    const source = `import type { FunnelStage } from './analysis/funnel.js';
import type { WaterfallStep } from './analysis/waterfall.js';
export const a = (stage: FunnelStage) => stage.value;
export const b = (step: WaterfallStep | undefined) => step?.['value'];
export const c = ({ value }: FunnelStage) => value;
export const d = (stage: FunnelStage) => stage.label;
export const e = (other: { value: number }) => other.value;
export function stageValue(stage: FunnelStage) { return stage.value; }
`;
    const host = ts.createCompilerHost({});
    const read = host.readFile.bind(host);
    const getSource = host.getSourceFile.bind(host);
    host.readFile = path => (path === probe ? source : read(path));
    host.fileExists = path => path === probe || ts.sys.fileExists(path);
    host.getSourceFile = (path, version, ...rest) =>
      path === probe
        ? ts.createSourceFile(path, source, version)
        : getSource(path, version, ...rest);
    const program = ts.createProgram({
      rootNames: [probe],
      options: {
        module: ts.ModuleKind.NodeNext,
        moduleResolution: ts.ModuleResolutionKind.NodeNext,
        target: ts.ScriptTarget.ES2022,
        strict: true,
        noEmit: true,
        skipLibCheck: true,
      },
      host,
    });
    expect(placeholderReads(program, [probe])).toEqual([
      'src/__measured_probe__.ts:3',
      'src/__measured_probe__.ts:4',
      'src/__measured_probe__.ts:5',
    ]);
  });
});
