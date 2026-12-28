---
title: '生成器 CLI'
description: '生成器 CLI — @ahoo-wang/wow-generator'
---

# 生成器 CLI

`wow-generator generate` 读取 JSON 或 YAML 格式的 Wow Manifest 或 OpenAPI 3.x 文档并写入 TypeScript：Manifest 生成基于 `@ahoo-wang/wow-client` 的类型化客户端，OpenAPI 文档生成它的模型与装饰器 API 客户端。输出不取决于运行目录装了哪些包，但编译输出的项目需要安装它们，见[生成产物](./generated-output)。

## 选项

| 选项                               | 必填/默认值                   | 含义                                                                        |
| ---------------------------------- | ----------------------------- | --------------------------------------------------------------------------- |
| `-i, --input <file>`               | 必填                          | Wow Manifest（`GET /wow/manifest`，服务只有设置 `wow.http.manifest.enabled: true` 才提供；它提交的 `manifest/baseline.json` 则不需要）或 OpenAPI 3.x 文档的本地路径或 HTTP/HTTPS URL |
| `-o, --output <path>`              | `src/generated`               | 输出根目录，相对当前工作目录解析                                            |
| `-c, --config <file>`              | `./wow-generator.config.json` | 生成器配置，见[配置](./configuration)；显式指定的文件必须存在               |
| `-H, --header <header>`            | 无；可重复                    | 输入或配置为 HTTP/HTTPS URL 时发送的 `Name: value` 请求头                   |
| `--timeout <ms>`                   | `30000`                       | 获取 HTTP/HTTPS 输入或配置的超时毫秒数，超时即放弃                          |
| `--schema-docs <mode>`             | `summary`                     | OpenAPI 模型文档注释的内容：`summary`（标题、描述、约束）或 `full`（另含 JSON schema）；Manifest 输入下会被忽略 |
| `--emit-schemas`                   | 关闭                          | 从 Wow Manifest 为每个上下文写出机器可读的 JSON Schema 与带类型的 `$defs` 枚举键（`<Context>Schemas`、`<Context>EnumDefKeys`、`<Context>EnumDefKey`、`<Context>EnumValue`）到 `<context>/schemas.ts`；OpenAPI 文档下会被忽略 |
| `--namespace-exports`              | 关闭                          | 从 Wow Manifest 在根 `index.ts` 中将每个限界上下文按其 PascalCase 命名空间再导出（`export * as <Context>`），以避免跨服务 `TS2308` 冲突；OpenAPI 文档下会被忽略 |
| `--strict`                         | 关闭                          | 本次运行有警告时以退出码 4 结束                                             |
| `--check`                          | 关闭                          | 什么也不写：输出目录与本次运行要写的不同时，列出这些文件并以退出码 6 结束 |
| `--verbose`                        | 关闭                          | 输出每一步（带时间戳），失败时输出原因和堆栈                                |
| `--quiet`                          | 关闭                          | 只输出警告和错误                                                            |
| `-v, --version`                    | 根命令                        | 输出包版本                                                                  |
| `-h, --help`                       | 根命令/子命令                 | Commander 帮助                                                              |

没有实现 watch、dry-run、framework、client-name 或 model-only 开关。

需要令牌的文档可以通过请求头获取，例如从环境变量读取令牌：

```bash
pnpm exec wow-generator generate -i https://api.example.com/v3/api-docs \
  -H "Authorization: Bearer $API_TOKEN" --timeout 60000 -o ./src/generated
```

## 输出

默认只输出警告、错误和一行摘要，摘要包含文件数、输出目录、读取的配置和警告数：

```text
Generated 3 files into ./src/generated with wow-generator.config.json, 1 warning
```

`--verbose` 输出每一步并带时间戳；`--quiet` 不输出摘要。只有在终端（TTY）且未设置 `NO_COLOR` 时才带符号，CI 日志和管道保持纯文本。

## 完整本地运行

把下面完整的 JSON 文档保存为 `openapi.json`。它定义一个 GET 操作及响应模型；生成期间不会请求该服务。

```json
{
  "openapi": "3.0.3",
  "info": {
    "title": "Items",
    "version": "1.0.0"
  },
  "tags": [
    {
      "name": "Items"
    }
  ],
  "paths": {
    "/items/{id}": {
      "get": {
        "operationId": "getItem",
        "tags": ["Items"],
        "parameters": [
          {
            "name": "id",
            "in": "path",
            "required": true,
            "schema": {
              "type": "string"
            }
          }
        ],
        "responses": {
          "200": {
            "description": "Found",
            "content": {
              "application/json": {
                "schema": {
                  "$ref": "#/components/schemas/Item"
                }
              }
            }
          }
        }
      }
    }
  },
  "components": {
    "schemas": {
      "Item": {
        "type": "object",
        "required": ["id"],
        "properties": {
          "id": {
            "type": "string"
          }
        }
      }
    }
  }
}
```

把下面配置保存为 `tsconfig.json`。编译生成结果前安装[运行时依赖](./generated-output)。[文档与操作](https://fetcher.ahoo.me/zh/reference/openapi/documents-and-operations)中的 TypeScript 编写示例是另一种格式，不是 CLI 的 JSON 输入。

```json
{
  "compilerOptions": {
    "target": "ES2022",
    "module": "ESNext",
    "moduleResolution": "bundler",
    "strict": true,
    "skipLibCheck": true,
    "experimentalDecorators": true,
    "emitDecoratorMetadata": true,
    "noEmit": true
  },
  "include": ["src/**/*.ts"]
}
```

```bash
pnpm add -D @ahoo-wang/wow-generator typescript
pnpm exec wow-generator generate -i ./openapi.json -o ./src/generated
pnpm exec tsc --noEmit -p ./tsconfig.json
```

仓库 fixture 构建后，从 `typescript/wow-generator` 目录运行：

```bash
node dist/cli.js generate -i "$PWD/test/manifests/eshop-ordering.json" -o /tmp/wow-demo-generated
```

## 失败与退出码

| 退出码 | 类别 | 触发条件                                                                               |
| ------ | ---- | -------------------------------------------------------------------------------------- |
| 0      | 成功 | 文件已写出；或已输出 `--help`、`help <command>`、`--version`                          |
| 1      | 内部 | 意外错误，即生成器自身的缺陷；加 `--verbose` 重跑可看到堆栈                            |
| 2      | 输入 | 输入读不到或取不到、既不是 JSON 也不是 YAML、Wow Manifest 的 `format` 不受支持或含有未知的 `requires` 标记、不是 OpenAPI 3.x 文档；或命令行不合法：选项值无效（`--timeout abc`）、缺少必填选项或选项的值、未知选项或命令、没有给出命令 |
| 3      | 配置 | 配置读不到、解析不了或校验不通过；配置先于文档读取                                     |
| 4      | 规范 | 文档描述的代码无法生成：`$ref` 指向不存在的目标、循环引用、外部引用或生成器不跟随的引用（见[名字与 schema](./generated-output#名字与-schema)）、两个 schema 生成同一个模型、两个操作生成同一个方法、Wow 元数据格式错误；或开启了 `--strict` 且本次运行有警告 |
| 5      | 输出 | 输出目录无法按要求写入：清单 `.wow-generator.json` 解析不了、由更新版本的 wow-generator 写出或根本不是清单（见[输出所有权](./generated-output#所有权与失败)）、路径越出输出目录，或写入、删除文件失败 |
| 6      | 检查 | 开启了 `--check` 且输出目录与本次运行要写的不同：要写的文件缺失或字节不同，上一次运行的 `.wow-generator.json` 记录、本次不再写的文件仍在，或要写的清单不同。每一项按它在输出目录中的路径列出，什么也不写。没有任何清单记录的文件从不比较 |
| 130    | 中断 | SIGINT（Ctrl-C）：在下一步停下；已开始写入时写完这些文件，不删陈旧文件，清单保持上一次完整运行的样子。再按一次 Ctrl-C 立即结束进程 |

失败时只输出一行，写明文件或 URL 以及出错原因；`--verbose` 会附上原因和堆栈。Commander 拒绝的命令行（缺少 `-i`、未知选项或命令）会输出 Commander 的提示并以退出码 2 结束，此时什么都还没读。格式根据内容识别，不依赖扩展名。

HTTP 加载在响应不是 2xx（如 `HTTP 401 Unauthorized`）、网络错误或 `--timeout` 超时时失败，不会把错误页当作文档解析。任何 `http:` 或 `https:` URL 都被接受，包括内网地址：CLI 不过滤主机，只传入可信的 URL。Swagger 2.0 文档会被拒绝，并提示先转换（例如用 swagger2openapi）；OpenAPI 3.1 文档可以没有 `paths`。

只有默认配置文件不存在时不报错。`-c` 指定的配置不存在，或任何配置读不到、解析不了、校验不通过，都以退出码 3 失败，见[配置](./configuration)。依赖进程成功退出前，应检查警告及[输出所有权](./generated-output)；CI 可用 `--strict` 把警告变为失败。

## 实现源码

[typescript/wow-generator/src/cli.ts](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-generator/src/cli.ts)

[typescript/wow-generator/src/cli/runGenerate.ts](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-generator/src/cli/runGenerate.ts)

[typescript/wow-generator/src/input/parsers.ts](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-generator/src/input/parsers.ts)

[typescript/wow-generator/src/input/resources.ts](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-generator/src/input/resources.ts)
