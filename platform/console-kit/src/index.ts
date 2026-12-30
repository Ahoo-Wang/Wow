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

export { cn } from "./lib/utils.js";
export {
  CONSOLE_CONFIG_PATH,
  ConsoleConfigError,
  DEFAULT_CONSOLE_CONFIG,
  loadConsoleConfig,
  type ConsoleConfig,
  type ConsoleConfigFailure,
  type ConsoleViewStoreConfig,
} from "./services/config.js";
export { REQUEST_TIMEOUT } from "./services/requestTimeout.js";
export {
  isUnknownOutcome,
  problemText,
  unknownOutcome,
} from "./services/commandOutcome.js";
export {
  noRefresh,
  SignOutOnUnauthorized,
  withCoSec,
} from "./services/cosec.js";
export {
  COSEC_DEFAULT_TENANT,
  DEFAULT_TENANT,
  VIEW_STORE_SHARED_WRITER_ROLE,
  VIEW_STORE_SYSTEM_WRITER_ROLE,
  ConsoleCallerStore,
  callerHeaders,
  callerKey,
  consoleViewStorePermissions,
  forgetOnChange,
  hasRole,
  parseRoles,
  readCaller,
  tokenCaller,
  type CallerStoreOptions,
  type ConsoleCaller,
  type SignedOut,
} from "./services/caller.js";
export {
  createI18n,
  resolveLocale,
  type ConsoleI18n,
  type WordValues,
} from "./views/i18n.js";
export {
  LOCALES,
  scoped,
  textKeys,
  type Locale,
  type Words,
} from "./views/words.js";
