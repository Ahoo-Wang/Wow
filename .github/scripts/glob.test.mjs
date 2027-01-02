/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { globRegExp } from './glob.mjs';

test('globRegExp matches dot-directories, segment boundaries, wildcards and prefixes', () => {
  const docs = globRegExp('documentation/**');
  assert.equal(docs.test('documentation/docs/.vitepress/config.ts'), true);
  assert.equal(docs.test('documentation/README.md'), true);

  const github = globRegExp('.github/**');
  assert.equal(github.test('.github/workflows/ci.yml'), true);

  const anyHidden = globRegExp('**/foo.md', { exact: true });
  assert.equal(anyHidden.test('a/.hidden/foo.md'), true);
  assert.equal(anyHidden.test('foo.md'), true);
  assert.equal(anyHidden.test('a/myfoo.md'), false);

  const prefix = globRegExp('api/ap');
  assert.equal(prefix.test('api/ap'), true);
  assert.equal(prefix.test('api/ap/x.kt'), true);
  assert.equal(prefix.test('api/api/build.gradle.kts'), false);

  const exact = globRegExp('examples/**/generated/*.kt', { exact: true });
  assert.equal(exact.test('examples/generated/A.kt'), true);
  assert.equal(exact.test('examples/eshop/generated/A.kt'), true);
  assert.equal(exact.test('examples/eshop/generated/sub/A.kt'), false);
});
