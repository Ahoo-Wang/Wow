/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/**
 * Module format problems in the workspace manifests of the public packages.
 * Every published package ships ES modules only ("type": "module", no "main",
 * no "require" condition, and each code export maps `import` and `default` to
 * the same ES module) so one application always loads one copy of each.
 */
export function moduleFormatProblems(manifests) {
  const problems = [];
  for (const [dir, manifest] of Object.entries(manifests)) {
    if (manifest.type !== 'module')
      problems.push(
        `${dir}: type is ${manifest.type}; published packages are ESM-only ("type": "module")`,
      );
    if (manifest.main !== undefined)
      problems.push(
        `${dir}: main is ${manifest.main}; ESM-only packages export through "exports" without "main"`,
      );
    for (const [subpath, target] of Object.entries(manifest.exports ?? {})) {
      if (
        subpath === './package.json' ||
        (typeof target === 'string' && target.endsWith('.css'))
      )
        continue;
      if (typeof target !== 'object' || target === null) {
        problems.push(
          `${dir}: export ${subpath} must declare types, import and default`,
        );
        continue;
      }
      if ('require' in target)
        problems.push(
          `${dir}: export ${subpath} declares a require condition; published packages are ESM-only`,
        );
      const { types, import: esm, default: fallback } = target;
      if (
        typeof types !== 'string' ||
        typeof esm !== 'string' ||
        typeof fallback !== 'string'
      ) {
        problems.push(
          `${dir}: export ${subpath} must declare string types, import and default targets`,
        );
        continue;
      }
      if (
        types.endsWith('.d.cts') ||
        esm.endsWith('.cjs') ||
        fallback.endsWith('.cjs')
      )
        problems.push(
          `${dir}: export ${subpath} points at a CommonJS file; published packages are ESM-only`,
        );
      if (esm !== fallback)
        problems.push(
          `${dir}: export ${subpath} has import ${esm} != default ${fallback}; import and require(esm) must load one module`,
        );
    }
  }
  return problems;
}

/**
 * CommonJS script run inside the fresh consumer project to verify every entry
 * resolves to a single module instance across `require()` and `import()`, and
 * that `WowViewStore`'s `instanceof WowProblemError` and `requestIdOf` share
 * that single `@ahoo-wang/wow-client` copy.
 */
export function singleCopyProbe(entries) {
  return `
    (async () => {
      const failures = [];
      for (const [specifier, exported] of ${JSON.stringify(entries)}) {
        const cjs = require(specifier);
        const esm = await import(specifier);
        if (!Object.is(cjs[exported], esm[exported]))
          failures.push(specifier + ' (' + exported + ') resolved to two copies across require and import');
      }
      const clientCjs = require('@ahoo-wang/wow-client');
      const clientEsm = await import('@ahoo-wang/wow-client');
      if (clientCjs.WowProblemError !== clientEsm.WowProblemError)
        failures.push('WowProblemError differs between require and import');
      if (clientCjs.requestIdOf !== clientEsm.requestIdOf)
        failures.push('requestIdOf differs between require and import');
      const problem = new clientCjs.WowProblemError({
        title: 'Forbidden',
        status: 403,
        code: clientCjs.FrameworkErrorCodes.AUTH_FORBIDDEN,
      });
      if ((await clientEsm.toWowProblemError(problem)) !== problem)
        failures.push('toWowProblemError did not recognize a CJS WowProblemError');
      const commands = new clientCjs.CommandClient({
        fetcher: { fetch: async () => { throw new Error('offline'); } },
      });
      let cmdError;
      try {
        await commands.send({
          command: 'shop.cart.Add',
          body: {},
          aggregateId: 'c-1',
          requestId: 'req-single-copy',
        });
      } catch (error) {
        cmdError = error;
      }
      if (clientEsm.requestIdOf(cmdError) !== 'req-single-copy')
        failures.push('requestIdOf lost the request id across require and import: ' + clientEsm.requestIdOf(cmdError));
      const { WowViewStore } = require('@ahoo-wang/wow-view-store');
      const { ViewStoreError } = require('@ahoo-wang/wow-view-engine');
      const store = new WowViewStore({
        fetcher: { fetch: async () => { throw problem; } },
      });
      let storeError;
      try {
        await store.list('orders');
      } catch (error) {
        storeError = error;
      }
      if (!(storeError instanceof ViewStoreError) || storeError.code !== 'FORBIDDEN')
        failures.push('WowViewStore did not recognize CJS WowProblemError: got ' + storeError?.constructor?.name + ' ' + storeError?.code);
      const registryCjs = require('@ahoo-wang/wow-view-engine/tool-registry');
      const registryEsm = await import('@ahoo-wang/wow-view-engine/tool-registry');
      const reactCjs = require('@ahoo-wang/wow-view-engine/react');
      const reactEsm = await import('@ahoo-wang/wow-view-engine/react');
      const toolsCjs = require('@ahoo-wang/wow-view-engine/tools');
      const toolsEsm = await import('@ahoo-wang/wow-view-engine/tools');
      if (!Object.is(registryCjs.ToolRegistryContext, reactCjs.ToolRegistryContext))
        failures.push('ToolRegistryContext differs between CJS /tool-registry and CJS /react');
      if (!Object.is(registryEsm.ToolRegistryContext, reactEsm.ToolRegistryContext))
        failures.push('ToolRegistryContext differs between ESM /tool-registry and ESM /react');
      if (!Object.is(registryCjs.ToolRegistryContext, reactEsm.ToolRegistryContext))
        failures.push('ToolRegistryContext differs between CJS /tool-registry and ESM /react');
      if (!Object.is(registryEsm.useToolRegistry, reactEsm.useToolRegistry))
        failures.push('useToolRegistry differs between ESM /tool-registry and ESM /react');
      if (!Object.is(registryEsm.createViewToolRegistry, toolsEsm.createViewToolRegistry))
        failures.push('createViewToolRegistry differs between ESM /tool-registry and ESM /tools');
      if (!Object.is(registryCjs.createViewToolRegistry, toolsCjs.createViewToolRegistry))
        failures.push('createViewToolRegistry differs between CJS /tool-registry and CJS /tools');
      if (failures.length > 0) throw new Error(failures.join('; '));
    })().catch(error => { console.error(error); process.exitCode = 1; });
  `;
}
