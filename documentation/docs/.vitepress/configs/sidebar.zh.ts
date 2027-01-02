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

import type {DefaultTheme} from "vitepress/types/default-theme";

// 指南优先（客户端、视图引擎、AI 工具），随后是折叠的各包参考。
const viewEngineGuides: DefaultTheme.SidebarItem = {
    base: '/zh/typescript/view-engine/',
    text: '视图引擎',
    items: [
        {text: '核心概念', link: 'index.html'},
        {text: '定义视图', link: 'definitions'},
        {text: '接入宿主', link: 'host'},
        {text: '操作', link: 'actions'},
        {text: '视图存在哪里', link: 'storage'},
        {text: '主题', link: 'theming'},
        {text: '可访问性', link: 'accessibility'},
        {text: '内容安全策略', link: 'csp'},
    ],
}

const aiToolsGuides: DefaultTheme.SidebarItem = {
    base: '/zh/typescript/',
    text: 'AI 工具',
    items: [
        {text: 'AI 工具（wow-ai-tools）', link: 'ai-tools'},
    ],
}

const viewEngineReference: DefaultTheme.SidebarItem[] = [
    {
        base: '/zh/reference/typescript/wow-view-engine/',
        text: 'wow-view-engine',
        collapsed: true,
        items: [
            {text: '入口与契约', link: 'index.html'},
            {text: '引擎与资源', link: 'engine'},
            {text: '定义与字段类型', link: 'definitions'},
            {text: '宿主接线', link: 'host'},
            {text: '工作台与嵌入', link: 'components'},
            {text: 'React Hooks', link: 'react'},
            {text: '持久化端口', link: 'store'},
            {text: '测试工具', link: 'testing'},
            {text: 'Issue code', link: 'issues'},
            {
                // 生成的符号索引只有英文版。
                base: '/reference/typescript/wow-view-engine/',
                text: '符号索引（英文）',
                collapsed: true,
                items: [
                    {text: '根入口', link: 'symbols'},
                    {text: '/react', link: 'symbols-react'},
                    {text: '/spi', link: 'symbols-spi'},
                    {text: '/ui', link: 'symbols-ui'},
                    {text: '/testing', link: 'symbols-testing'},
                    {text: '/react-router', link: 'symbols-react-router'},
                ],
            },
        ],
    },
    {
        base: '/zh/reference/typescript/wow-view-store/',
        text: 'wow-view-store',
        collapsed: true,
        items: [
            {text: 'Store 与合同', link: 'index.html'},
            // 生成的符号索引只有英文版。
            {text: '符号索引（英文）', base: '/reference/typescript/wow-view-store/', link: 'symbols'},
        ],
    },
]

const typescriptZh: DefaultTheme.SidebarItem[] = [
    {
        base: '/zh/typescript/',
        text: 'TypeScript 客户端',
        items: [
            {text: '概览', link: 'index.html'},
            {text: '生成客户端', link: 'generate'},
            {text: '发送命令', link: 'commands'},
            {text: '读取与查询', link: 'queries'},
            {text: 'React Hooks', link: 'react'},
            {text: '从任意 OpenAPI 文档生成', link: 'openapi-client'},
            {text: '认证与拦截器', link: 'authentication'},
            {text: '兼容性与版本', link: 'compatibility'},
            {text: '排障', link: 'troubleshooting'},
        ],
    },
    viewEngineGuides,
    aiToolsGuides,
    {
        base: '/zh/reference/typescript/wow-client/',
        text: 'wow-client',
        collapsed: true,
        items: [
            {text: '概览', link: 'index.html'},
            // 生成的符号索引只有英文版。
            {text: '根入口（英文）', base: '/reference/typescript/wow-client/', link: 'symbols'},
            {text: '/dsl（英文）', base: '/reference/typescript/wow-client/', link: 'symbols-dsl'},
            {text: '/errors（英文）', base: '/reference/typescript/wow-client/', link: 'symbols-errors'},
            {text: '/routes（英文）', base: '/reference/typescript/wow-client/', link: 'symbols-routes'},
            {text: '/spi（英文）', base: '/reference/typescript/wow-client/', link: 'symbols-spi'},
            {text: '/testing（英文）', base: '/reference/typescript/wow-client/', link: 'symbols-testing'},
        ],
    },
    {
        base: '/reference/typescript/wow-ai-tools/',
        text: 'wow-ai-tools',
        collapsed: true,
        items: [
            {text: '根入口（英文）', link: 'symbols'},
            {text: '/client（英文）', link: 'symbols-client'},
            {text: '/registry（英文）', link: 'symbols-registry'},
            {text: '/view（英文）', link: 'symbols-view'},
        ],
    },
    {
        base: '/zh/reference/typescript/wow-react/',
        text: 'wow-react',
        collapsed: true,
        items: [
            {text: '概览', link: 'index.html'},
            {text: '符号索引（英文）', base: '/reference/typescript/wow-react/', link: 'symbols'},
        ],
    },
    {
        base: '/zh/reference/typescript/wow-generator/',
        text: 'wow-generator',
        collapsed: true,
        items: [
            {text: '概览', link: 'index.html'},
            {text: 'CLI', link: 'cli'},
            {text: '配置', link: 'configuration'},
            {text: '程序化 API', link: 'programmatic-api'},
            {text: '生成产物与重新生成', link: 'generated-output'},
            {text: '符号索引', link: 'symbols'},
        ],
    },
    ...viewEngineReference,
]

export const sidebarZh: DefaultTheme.Sidebar = {
    '/zh/typescript/': typescriptZh,
    '/zh/reference/typescript/': typescriptZh,
    '/zh/data/': [
        {
            text: '数据与 AI',
            base: '/zh/data/',
            items: [
                {text: 'Wow 系统中的数据', link: 'index.html'},
                {text: '分析查询', link: 'querying'},
                {text: '数据集与分析目录', link: 'datasets'},
                {text: 'Wow Insights 与联邦 BFF', link: 'insights'},
                {text: '工作台', link: 'workbench'},
                {text: '让 Agent 回答', link: 'agents'},
                {text: 'AI 工具（wow-ai-tools）', base: '/zh/typescript/', link: 'ai-tools'},
            ],
        },
    ],
    '/zh/operate/': [
        {
            base: '/zh/operate/',
            text: '部署与配置',
            items: [
                {text: '运行 Wow', link: 'index.html'},
                {text: '部署模型', link: 'topology'},
                {text: '配置服务', link: 'configuration'},
                {text: 'Kubernetes', link: 'kubernetes'},
                {text: 'Spring Cloud 服务发现', link: 'spring-cloud'},
            ],
        },
        {
            base: '/zh/operate/',
            text: '存储与 Sink',
            items: [
                {text: '选择存储', link: 'choosing-storage'},
                {text: 'PostgreSQL', link: 'postgresql'},
                {text: 'MongoDB', link: 'mongodb'},
                {text: 'Kafka', link: 'kafka'},
                {text: 'ClickHouse', link: 'clickhouse'},
                {text: 'Elasticsearch', link: 'elasticsearch'},
            ],
        },
        {
            base: '/zh/operate/',
            text: '安全与控制台',
            items: [
                {text: '保护部署', link: 'security'},
                {text: 'ops 服务与控制台', link: 'ops-console'},
                {text: '数据目录控制台', link: 'analytics-catalog-console'},
            ],
        },
        {
            base: '/zh/operate/',
            text: '上线后运维',
            items: [
                {text: '健康、指标与追踪', link: 'observability'},
                {text: '伸缩与容量', link: 'scaling'},
                {text: '容量规划', link: 'performance'},
                {text: '备份与恢复', link: 'backup'},
                {text: '重建与重放', link: 'replay'},
                {text: '升级部署', link: 'upgrades'},
                {text: '故障排查', link: 'troubleshooting'},
            ],
        },
    ],
    '/zh/migrate/': [
        {
            base: '/zh/migrate/',
            text: '从 9.x 迁移',
            items: [
                {text: '从 9.x 迁移', link: 'index.html'},
                {text: 'V10 中的 9.x 能力', link: 'capabilities'},
                {text: '迁移源码', link: 'source'},
                {text: '配置项', link: 'configuration'},
                {text: 'HTTP 与 TypeScript 客户端', link: 'http-and-clients'},
                {text: '迁移数据', link: 'data'},
                {text: '切换', link: 'cutover'},
                {text: '平台服务', link: 'platform'},
                {text: '指标与 Span', link: 'metrics'},
                {text: 'migrate-data 命令行', base: '/zh/reference/', link: 'migrate-data'},
            ],
        },
    ],
    '/zh/guide/': [
        {
            base: '/zh/guide/',
            text: '建模',
            items: [
                {text: '开发指南', link: 'index.html'},
                {text: '编写聚合', link: 'aggregates'},
                {text: '拒绝与错误码', link: 'rejections'},
                {text: '演进事件', link: 'event-evolution'},
                {text: '归属与访问', link: 'ownership'},
                {text: '唯一键', link: 'unique-keys'},
                {text: '从其他系统导入', link: 'importing'},
            ],
        },
        {
            base: '/zh/guide/',
            text: '流程',
            items: [
                {text: '编写 Saga', link: 'sagas'},
                {text: '投影与反应器', link: 'projections'},
                {text: '定时命令', link: 'scheduling'},
                {text: '失败与重试', link: 'failures'},
            ],
        },
        {
            base: '/zh/guide/',
            text: '读侧',
            items: [
                {text: '读取状态', link: 'reading-state'},
                {text: '查询快照', link: 'queries'},
                {text: '查询事件流', link: 'event-queries'},
                {text: '发布数据集', link: 'datasets'},
            ],
        },
        {
            base: '/zh/guide/',
            text: '跨上下文',
            items: [
                {text: '发布与消费事件流', link: 'published-streams'},
                {text: '调用其他服务', link: 'calling-services'},
                {text: '从其他服务调用 Wow', link: 'calling-from-other-services'},
            ],
        },
        {
            base: '/zh/guide/',
            text: '契约',
            items: [
                {text: '提供和调用 HTTP API', link: 'http'},
                {text: '服务路由', link: 'service-routes'},
                {text: 'Manifest 与兼容', link: 'manifest'},
                {text: 'OpenAPI 与 springdoc', link: 'openapi'},
                {text: '编译器生成什么', link: 'generated-code'},
            ],
        },
        {
            base: '/zh/guide/',
            text: '测试',
            items: [
                {text: '测试领域代码', link: 'testing'},
                {text: '测试服务', link: 'testing-services'},
            ],
        },
        {
            base: '/zh/guide/',
            text: '宿主',
            items: [
                {text: '在 Spring Boot 上运行', link: 'spring-boot'},
                {text: 'Reactor、ID 与模型', link: 'extensions'},
                {text: '经 CoCache 共享状态', link: 'extensions/cocache'},
                {text: '不用 Spring 运行', link: 'without-spring'},
            ],
        },
        {
            base: '/zh/guide/',
            text: '实测',
            items: [
                {text: '性能', link: 'performance'},
            ],
        },
    ],
    '/zh/start/': [
        {
            base: '/zh/start/',
            text: '入门',
            items: [
                {text: '从这里开始', link: 'index.html'},
                {text: '为什么选择 Wow', link: 'why-wow'},
                {text: '快速开始', link: 'quickstart'},
                {text: '在已有服务中引入 Wow', link: 'existing-project'},
                {text: '教程：端到端的两个上下文', link: 'tutorial'},
                {text: 'Agent Skills', link: 'skills'},
            ],
        },
    ],
    '/zh/concepts/': [
        {
            base: '/zh/concepts/',
            text: '概念',
            items: [
                {text: '架构总览', link: 'index.html'},
                {text: '决定与演化', link: 'programming-model'},
                {text: '日志就是总线', link: 'event-log'},
                {text: '写：从准入到追加', link: 'write-path'},
                {text: '等待结果', link: 'waits'},
                {text: '订阅、失败与重放', link: 'subscriptions'},
                {text: '读模型', link: 'read-models'},
                {text: '一份契约：Manifest', link: 'contract'},
                {text: '从模型到视图、分析与 AI', link: 'views-datasets-ai'},
                {text: '身份、租户与访问', link: 'identity'},
                {text: '上下文之间', link: 'cross-context'},
            ],
        },
    ],
    '/zh/reference/': [
        {
            base: '/zh/reference/',
            text: '协议与核心规范',
            items: [
                {text: '术语表', link: 'glossary'},
                {text: 'HTTP API', link: 'http'},
                {text: '查询语言', link: 'query-language'},
                {text: '线上协议', link: 'protocols'},
                {text: 'JSON 中的值', link: 'json-values'},
                {text: '指标、Span 与健康', link: 'observability'},
            ],
        },
        {
            base: '/zh/reference/',
            text: '契约与编译规则',
            items: [
                {text: 'Schema 与序列化', link: 'schema-and-serialization'},
                {text: '兼容性规则', link: 'compatibility-rules'},
                {text: '脱敏与可见性', link: 'masking-and-visibility'},
                {text: '重试与幂等', link: 'retry-and-idempotency'},
                {text: 'Test DSL 参考', link: 'test-dsl'},
            ],
        },
        {
            base: '/zh/reference/',
            text: '自动生成参考',
            items: [
                {text: '配置项', link: 'configuration'},
                {text: '模块配置项', link: 'module-configuration'},
                {text: '错误码', link: 'error-codes'},
                {text: '注解', link: 'annotations'},
                {text: 'Manifest 格式', link: 'manifest'},
                {text: '模块与制品', link: 'modules'},
                {text: 'API 级别', link: 'api-levels'},
            ],
        },
        {
            base: '/zh/reference/',
            text: '命令行与 TypeScript',
            items: [
                {text: 'migrate-data 命令行', link: 'migrate-data'},
                {text: 'TypeScript 包参考', link: 'typescript/'},
            ],
        },
    ],
    '/zh/contribute/': [
        {
            base: '/zh/contribute/',
            text: '参与贡献',
            items: [
                {text: '代码库导览', link: 'index.html'},
                {text: '测试层次', link: 'testing'},
                {text: '编写后端', link: 'backends'},
                {text: '设计记录', link: 'design-records'},
                {text: '文档治理', link: 'documentation'},
            ],
        },
    ],
}
