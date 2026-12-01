// GitHub Pages 站点根地址：分享卡片里的图片必须是公开可访问的绝对 URL
const SITE = 'https://yangziwen.github.io/cordis-java/';
const LOGO = SITE + 'logo.png';
const OG_DESC = '以 cordis-java 为标本，讲清一个可长期运行的 agent 由哪些零件构成、每处设计取舍的代价。';

module.exports = {
    title: 'Cordis-Java 教程',
    description: '从 0 构建一个 Agent：以 cordis-java 为标本，讲清楚一个可长期运行的 agent 到底由哪些零件构成',
    base: '/cordis-java/',
    head: [
        // 站点图标与触屏图标：由 logo.svg 渲染为 512×512 PNG
        // 路径不要手写 base 前缀，VuePress 会自动拼接
        ['link', { rel: 'icon', type: 'image/png', href: '/logo.png' }],
        ['link', { rel: 'apple-touch-icon', href: '/logo.png' }],
        ['meta', { name: 'theme-color', content: '#0F2557' }],

        // 分享卡片（Open Graph / Twitter Card）
        // 缩略图直接用方形标识：IM 的链接卡片把缩略图裁剪为 1:1，方图不会丢内容
        // 注意：og:image 必须是位图，SVG 不被主流聊天工具的卡片解析器支持
        ['meta', { property: 'og:type', content: 'website' }],
        ['meta', { property: 'og:site_name', content: 'Cordis-Java 教程' }],
        ['meta', { property: 'og:locale', content: 'zh_CN' }],
        ['meta', { property: 'og:title', content: '从 0 构建一个 Agent' }],
        ['meta', { property: 'og:description', content: OG_DESC }],
        ['meta', { property: 'og:url', content: SITE }],
        ['meta', { property: 'og:image', content: LOGO }],
        ['meta', { property: 'og:image:type', content: 'image/png' }],
        ['meta', { property: 'og:image:width', content: '1024' }],
        ['meta', { property: 'og:image:height', content: '1024' }],
        ['meta', { property: 'og:image:alt', content: 'Cordis-Java 教程' }],
        ['meta', { name: 'twitter:card', content: 'summary' }],
        ['meta', { name: 'twitter:title', content: '从 0 构建一个 Agent' }],
        ['meta', { name: 'twitter:description', content: OG_DESC }],
        ['meta', { name: 'twitter:image', content: LOGO }]
    ],
    themeConfig: {
        nav: [
            { text: '首页', link: '/' },
            { text: '课程目录', link: '/course/' },
            { text: 'GitHub', link: 'https://github.com/yangziwen/cordis-java', target: '_blank' }
        ],
        displayAllHeaders: true,
        sidebar: {
            '/course/': [
                {
                    title: '教程：从 0 构建一个 Agent',
                    path: '/course/',
                    collapsable: false,
                    sidebarDepth: 2,
                    children: [
                        ['', '00 · 课程总览'],
                        ['01-from-call-to-agent.md', '01 · 从一次模型调用到 agent'],
                        ['02-kernel-why.md', '02 · 为什么先要一个内核'],
                        ['03-thread-model.md', '03 · 主循环与扩展池'],
                        ['04-promise-and-events.md', '04 · Promise、Deferred 与事件'],
                        ['05-capability-layer.md', '05 · 能力层的形状'],
                        ['06-tool-contract.md', '06 · 工具的契约'],
                        ['07-agent-loop.md', '07 · agent loop'],
                        ['08-llm-wire.md', '08 · 模型适配层'],
                        ['09-memory.md', '09 · 记忆与会话'],
                        ['10-context-budget.md', '10 · 上下文预算'],
                        ['11-safety.md', '11 · 安全边界'],
                        ['12-serving.md', '12 · 服务化与可观测'],
                        ['13-verification.md', '13 · 验证与演进']
                    ]
                }
            ]
    },
        smoothScroll: false
    },
    plugins: [
        ['mermaidjs', { 'theme': 'default' }]
    ]
}
