/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { undocumentedDeclarations } from './api-report.mjs';

test('undocumentedDeclarations finds top-level exported and unexported declarations while ignoring members', () => {
  const report = [
    '// @public',
    'export class Documented {',
    '    // (undocumented)',
    '    member(): void;',
    '}',
    '',
    '// @public (undocumented)',
    'export interface MissingDoc {',
    '    x: number;',
    '}',
    '',
    '// @public (undocumented)',
    'type ForgottenUnexported = string | number;',
    '',
    '// @public (undocumented)',
    'export declare function overloaded(a: string): void;',
    '',
    '// @public (undocumented)',
    'export declare function overloaded(a: number): void;',
    '',
    '// @public (undocumented)',
    'export abstract class AbstractThing {}',
  ].join('\n');

  assert.deepEqual(undocumentedDeclarations(report), [
    'MissingDoc',
    'ForgottenUnexported',
    'overloaded',
    'AbstractThing',
  ]);
});
