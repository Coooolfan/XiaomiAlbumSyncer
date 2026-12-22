# Web 依赖库清单

本文档列出了 Xiaomi Album Syncer Web 子项目所使用的所有直接依赖库及其开源协议。

## 运行时依赖

| 依赖库 | 版本 | 开源协议 | 描述 |
|---|---|---|---|
| @codemirror/commands | 6.11.2 | MIT | CodeMirror 编辑命令与快捷键 |
| @codemirror/lang-json | 6.0.2 | MIT | CodeMirror JSON 语言支持 |
| @codemirror/language | 6.13.1 | MIT | CodeMirror 语言与高亮基础设施 |
| @codemirror/state | 6.7.6 | MIT | CodeMirror 编辑器状态管理 |
| @codemirror/theme-one-dark | 6.1.3 | MIT | CodeMirror One Dark 主题 |
| @codemirror/view | 6.44.3 | MIT | CodeMirror 编辑器视图 |
| @primeuix/themes | 2.0.3 | MIT | PrimeUI 主题包（3.x 已改用 PrimeUI 许可证） |
| @simplewebauthn/browser | 14.2.0 | MIT | WebAuthn 浏览器端支持 |
| @tailwindcss/vite | 4.3.5 | MIT | Tailwind CSS 的 Vite 插件 |
| @vue/devtools-api | 8.2.1 | MIT | Pinia 4 所需的 Vue DevTools API |
| ogl | 1.0.11 | Unlicense | WebGL 渲染库 |
| pinia | 4.1.1 | MIT | Vue 状态管理库 |
| primeicons | 7.0.0 | MIT | Prime UI 图标库（8.x 已改用 PrimeUI 许可证） |
| primevue | 4.5.5 | MIT | PrimeVue UI 组件库（5.x 已改用 PrimeUI 许可证） |
| tailwindcss | 4.3.5 | MIT | 工具类 CSS 框架 |
| vue | 3.5.48 | MIT | Vue 3 前端框架 |
| vue-i18n | 11.5.2 | MIT | Vue 国际化（中/英文） |
| vue-router | 5.7.6 | MIT | Vue 路由管理 |

## 构建工具与插件

| 插件/工具 | 版本 | 开源协议 | 描述 |
|---|---|---|---|
| @tsconfig/node24 | 24.0.6 | MIT | Node 24 的 TSConfig 基础配置 |
| @types/node | 24.19.5 | MIT | Node.js 24 TypeScript 类型定义 |
| @vitejs/plugin-vue | 6.1.2 | MIT | Vite Vue SFC 支持插件 |
| @vue/eslint-config-prettier | 10.2.0 | MIT | ESLint + Prettier 配置 |
| @vue/eslint-config-typescript | 14.9.0 | MIT | Vue + TypeScript ESLint 配置 |
| @vue/tsconfig | 0.9.1 | MIT | Vue TSConfig 基础配置 |
| adm-zip | 0.6.1 | MIT | ZIP 处理工具 |
| eslint | 10.17.0 | MIT | JavaScript/TypeScript 代码检查 |
| eslint-plugin-vue | 10.13.0 | MIT | Vue ESLint 规则集 |
| fs-extra | 11.4.1 | MIT | Node.js 文件系统增强库 |
| jiti | 2.7.0 | MIT | 运行时 TypeScript/ESM 加载器 |
| npm-run-all2 | 9.1.0 | MIT | npm 脚本并行/串行运行工具 |
| prettier | 3.10.3 | MIT | 代码格式化工具 |
| temp-dir | 3.0.0 | MIT | 获取系统临时目录路径 |
| typescript | 6.0.3 | Apache-2.0 | TypeScript 语言与编译器（typescript-eslint 暂不支持 TS 7） |
| uuid | 14.0.3 | MIT | UUID 生成库 |
| vite | 8.4.4 | MIT | Vite 构建工具 |
| vite-plugin-vue-devtools | 8.2.1 | MIT | Vue DevTools 集成插件 |
| vue-eslint-parser | 10.5.1 | MIT | ESLint Vue 单文件组件解析器 |
| vue-tsc | 3.4.3 | MIT | Vue TypeScript 类型检查 |

## 测试依赖

暂无独立测试依赖。

## 协议说明

- **MIT**: MIT License - 允许商业使用、修改、分发，需保留版权声明
- **Apache-2.0**: Apache License 2.0 - 允许商业使用、修改、分发，需保留版权和许可声明
- **Unlicense**: Unlicense - 公有领域授权，几乎不限制使用
