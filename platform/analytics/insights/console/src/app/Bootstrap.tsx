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

import {
  ConsoleBootstrap,
  type ConsoleBootstrapProps,
} from "@ahoo-wang/wow-console-kit/app";
import { useI18n } from "@/i18nContext.ts";

/** Starts the console on its server's configuration, in the language in force. */
export function Bootstrap({ start }: Pick<ConsoleBootstrapProps, "start">) {
  const { locale } = useI18n();
  return <ConsoleBootstrap locale={locale} start={start} />;
}
