import {DefaultTheme} from "vitepress/types/default-theme";

export const navbarZh: DefaultTheme.NavItem[] = [
    {
        text: '入门',
        activeMatch: '/zh/start/',
        items: [
            {text: '从这里开始', link: '/zh/start/'},
            {text: '为什么选择 Wow', link: '/zh/start/why-wow'},
            {text: '快速开始', link: '/zh/start/quickstart'},
            {text: '教程：端到端的两个上下文', link: '/zh/start/tutorial'},
            {text: '接入已有服务', link: '/zh/start/existing-project'},
            {text: '性能基准测试', link: '/zh/guide/performance'},
        ],
    },
    {text: '概念', link: '/zh/concepts/', activeMatch: '/zh/concepts/'},
    {
        text: '指南',
        activeMatch: '/zh/guide/',
        items: [
            {text: '开发指南', link: '/zh/guide/'},
            {text: '聚合', link: '/zh/guide/aggregates'},
            {text: 'Saga', link: '/zh/guide/sagas'},
            {text: '查询', link: '/zh/guide/queries'},
            {text: '归属与访问', link: '/zh/guide/ownership'},
            {text: 'Manifest 与兼容', link: '/zh/guide/manifest'},
            {text: '测试', link: '/zh/guide/testing'},
        ],
    },
    {
        text: 'TypeScript',
        activeMatch: '/zh/(typescript|reference/typescript)/',
        items: [
            {text: '概览', link: '/zh/typescript/'},
            {text: '生成客户端', link: '/zh/typescript/generate'},
            {text: '发送命令', link: '/zh/typescript/commands'},
            {text: '读取与查询', link: '/zh/typescript/queries'},
            {text: 'React Hooks', link: '/zh/typescript/react'},
            {text: '视图引擎', link: '/zh/typescript/view-engine/'},
            {text: 'AI 工具', link: '/zh/typescript/ai-tools'},
            {text: 'Storybook', link: '/storybook/', target: '_blank'},
        ],
    },
    {
        text: '数据与 AI',
        activeMatch: '/zh/data/',
        items: [
            {text: '数据概览', link: '/zh/data/'},
            {text: '分析查询', link: '/zh/data/querying'},
            {text: '数据集与分析目录', link: '/zh/data/datasets'},
            {text: 'Wow Insights 数据洞察', link: '/zh/data/insights'},
            {text: '交互式工作台', link: '/zh/data/workbench'},
            {text: 'AI 工具（wow-ai-tools）', link: '/zh/typescript/ai-tools'},
            {text: '让 Agent 回答', link: '/zh/data/agents'},
            {text: 'Agent Skills', link: '/zh/start/skills'},
        ],
    },
    {
        text: '运维',
        activeMatch: '/zh/(operate|migrate)/',
        items: [
            {text: '运行 Wow', link: '/zh/operate/'},
            {text: '部署模型', link: '/zh/operate/topology'},
            {text: '选择存储', link: '/zh/operate/choosing-storage'},
            {text: '保护部署', link: '/zh/operate/security'},
            {text: 'Kubernetes', link: '/zh/operate/kubernetes'},
            {text: 'ops 服务与控制台', link: '/zh/operate/ops-console'},
            {text: '升级部署', link: '/zh/operate/upgrades'},
            {text: '从 9.x 迁移', link: '/zh/migrate/'},
        ],
    },
    {
        text: '参考',
        activeMatch: '/zh/(reference/(?!typescript/)|contribute/)',
        items: [
            {
                text: '规范与契约',
                items: [
                    {text: '术语表', link: '/zh/reference/glossary'},
                    {text: 'HTTP API', link: '/zh/reference/http'},
                    {text: '查询语言', link: '/zh/reference/query-language'},
                    {text: '配置项', link: '/zh/reference/configuration'},
                    {text: '模块配置项', link: '/zh/reference/module-configuration'},
                    {text: '错误码', link: '/zh/reference/error-codes'},
                    {text: '注解', link: '/zh/reference/annotations'},
                    {text: 'Manifest 格式', link: '/zh/reference/manifest'},
                    {text: '模块与制品', link: '/zh/reference/modules'},
                    {text: '指标、Span 与健康', link: '/zh/reference/observability'},
                ],
            },
            {
                text: 'API 与项目',
                items: [
                    {text: 'TypeScript API', link: '/zh/reference/typescript/'},
                    {text: 'Kotlin API', link: '/dokka/index.html', target: '_blank'},
                    {text: '参与贡献', link: '/zh/contribute/'},
                    {text: '更新日志', link: 'https://github.com/Ahoo-Wang/Wow/releases'},
                ],
            },
        ],
    },
]
