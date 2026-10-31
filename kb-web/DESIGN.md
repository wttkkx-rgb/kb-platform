---
name: 企业知识库
description: 白色工作表面、浅灰画布与绿色行动色的现代知识工作台
colors:
  pine: "#16734c"
  pine-dark: "#105b3b"
  pine-soft: "#eaf5ee"
  paper: "#f5f7fa"
  paper-soft: "#f7f9fb"
  surface: "#ffffff"
  sunken: "#e9eef2"
  ink: "#1f2937"
  ink-2: "#475467"
  ink-3: "#637083"
  line: "#e1e6ec"
  line-soft: "#edf0f4"
  line-strong: "#bcc6d1"
  gold: "#8a5a12"
  gold-soft: "#fff7e7"
  danger: "#b73737"
  danger-soft: "#fff1f1"
typography:
  headline:
    fontFamily: "-apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Microsoft YaHei', 'Noto Sans SC', sans-serif"
    fontSize: "32px"
    fontWeight: 600
    lineHeight: 1.24
    letterSpacing: "-0.015em"
  title:
    fontFamily: "-apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Microsoft YaHei', 'Noto Sans SC', sans-serif"
    fontSize: "28px"
    fontWeight: 600
    lineHeight: 1.25
    letterSpacing: "-0.01em"
  body:
    fontFamily: "-apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Microsoft YaHei', 'Noto Sans SC', sans-serif"
    fontSize: "14px"
    lineHeight: 1.6
  answer:
    fontFamily: "-apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Microsoft YaHei', 'Noto Sans SC', sans-serif"
    fontSize: "15px"
    lineHeight: 1.85
  label:
    fontFamily: "-apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Microsoft YaHei', 'Noto Sans SC', sans-serif"
    fontSize: "12px"
    fontWeight: 500
  score:
    fontFamily: "'Cascadia Mono', 'Cascadia Code', 'SFMono-Regular', Consolas, monospace"
    fontSize: "11px"
rounded:
  inline-code: "4px"
  tag: "6px"
  control: "8px"
  surface: "12px"
spacing:
  xs: "4px"
  sm: "8px"
  md: "12px"
  base: "16px"
  lg: "24px"
  xl: "32px"
components:
  button-primary:
    backgroundColor: "{colors.pine}"
    textColor: "{colors.surface}"
    rounded: "{rounded.control}"
    padding: "8px 16px"
    height: "36px"
  button-primary-hover:
    backgroundColor: "{colors.pine-dark}"
    textColor: "{colors.surface}"
  button-secondary:
    backgroundColor: "transparent"
    textColor: "{colors.ink-2}"
    rounded: "{rounded.control}"
    padding: "8px 16px"
    height: "36px"
  input:
    backgroundColor: "{colors.surface}"
    textColor: "{colors.ink}"
    rounded: "{rounded.control}"
    height: "36px"
  nav-active:
    backgroundColor: "{colors.pine-soft}"
    textColor: "{colors.pine}"
    rounded: "{rounded.control}"
    padding: "0 12px"
    height: "42px"
  tag-primary:
    backgroundColor: "{colors.pine-soft}"
    textColor: "{colors.pine}"
    typography: "{typography.label}"
    rounded: "{rounded.tag}"
    padding: "0 8px"
    height: "24px"
  card:
    backgroundColor: "{colors.surface}"
    rounded: "{rounded.surface}"
  citation:
    backgroundColor: "{colors.surface}"
    textColor: "{colors.pine}"
    rounded: "{rounded.control}"
    padding: "10px 12px"
---

# Design System: 企业知识库

## Overview

**Creative North Star: "现代知识工作台"**

白色导航与工作表面放在浅灰画布上，绿色标记可执行的操作、当前位置与引用入口。界面保持明亮、清楚、克制，适合日常提问、阅读原文和表格管理。

标题与正文都使用系统无衬线字体，靠字号、字重、留白和细边框组织信息。用户已确认用这一方向替换纸本档案风；不再沿用纸色背景、深色档案栏、朱砂装饰与衬线大标题。

**Key Characteristics:**

- 白色工作表面与浅灰画布形成稳定层次。
- 绿色用于行动、选中与来源入口，语义状态另有明确颜色。
- 控件与内容表面采用两级圆角，常驻面板保持平实。
- 回答正文优先，来源紧随其后，检索细节按需展开。

本文于 2026-10-31 按 `src/styles/index.css`、`MainLayout.vue`、`ChatView.vue`、`AnswerMarkdown.vue` 与公共弹窗整理。frontmatter 是提取的 token；CSS 保留的 `paper`、`pine` 等名称不代表旧视觉方向。

## Colors

调色由冷静的灰白中性色和深绿色组成，警告与危险色只表达状态。

sidecar 的 `tonalRamp` 是生成的调色板预览色阶，不是新增的运行时颜色 token。

### Primary

- **行动绿**（`pine`）：主按钮、链接、当前导航、回答标签与引用入口。
- **深行动绿**（`pine-dark`）：主按钮和回答链接的悬停状态。
- **浅选中绿**（`pine-soft`）：选中的导航、会话和轻量绿色状态标签。

### Neutral

- **画布灰**（`paper`）：内容区与全局页面背景。
- **浅区块灰**（`paper-soft`）：表头、问题气泡、代码与说明区。
- **工作白**（`surface`）：侧栏、顶栏、输入、正文面板与对话框。
- **凹槽灰**（`sunken`）：进度轨道等内层底色。
- **正文墨色**（`ink`）：标题与阅读正文；**次级文字**（`ink-2`）用于表格和说明；**辅助文字**（`ink-3`）用于元信息与占位。
- **结构线**（`line`）、**软分隔**（`line-soft`）和**强调边框**（`line-strong`）：分别界定容器、内部行与悬停边界。

### 语义色

- **警告赭色**（`gold` / `gold-soft`）：警告、内容截断与依据不足的提示。
- **危险红**（`danger` / `danger-soft`）：错误、删除操作及其交互状态。
- 成功状态复用行动绿；信息状态复用辅助灰，不引入新的品牌强调色。

**The Action Color Rule.** 绿色优先说明“可以做什么、当前在哪里、从哪里核对”，不铺成大面积背景。

## Typography

**Display Font:** 与正文相同的系统无衬线字体。

**Body Font:** `font-ui`，按 frontmatter 中的系统字体栈回退，无需下载字体。

**Label/Mono Font:** 普通标签仍用 `font-ui`；分数、代码与排障信息使用 `font-mono`。

**Character:** 中文阅读与控件文字保持一致，层级来自字号与字重，不依赖宋体标题或装饰性英文标签。

### Hierarchy

- **Headline**：概览问候，使用 `headline`；窄屏在页面断点处收小。
- **Title**：共享页面标题使用 `title`；问答标题是局部变体（26px / 600 / 1.4），小屏降至 23px、22px。
- **Body**：普通界面使用 `body`；表格正文为 13px，辅助说明多为 12–13px。
- **Answer**：长回答使用 `answer`，阅读宽度不超过 74ch；Markdown 标题按 23 / 20 / 17 / 15px 分级。
- **Label**：标签使用 `label`，表单标签为 13px / 600；不把低对比细字当作主要信息。
- **Score**：检索分数使用 `score` 与等宽数字。登录主张是局部大标题（38px / 600 / 1.5），随断点降至 32px、26px。

## Layout

桌面采用左导航、顶栏和独立滚动的内容区：侧栏宽 232px，顶栏高 64px，内容最大宽度 1320px。桌面内容留白为上 30px、左右 32px、下 48px；标题、说明、工具条、主体依次排列，筛选与操作允许换行。

不超过 1080px 时，侧栏变为带遮罩的抽屉，顶栏出现菜单按钮，内容左右留白改为 22px。不超过 640px 时，顶栏高 60px、内容左右留白 16px，日期隐藏，表单标签改为上下排列。问答在 740px 以下让标题和操作分行；登录与概览另有局部断点，具体值见 sidecar 的断点说明。

问答由顶部工具区、名称选库区、可滚动的回答面板和底部输入区组成。桌面回答面板内边距为 26px 34px 32px，小屏改为 20px 16px 26px。问题右对齐，回答左对齐；引用在正文之后，检索详情默认折叠。会话历史保留为按需弹出的面板。

表格和代码在自己的容器内横向滚动，不把页面撑宽。回答流在用户靠近底部时跟随，上翻阅读时保留位置，并提供“回到最新回答”。窗口过矮时允许外层内容滚动，避免隐藏必要操作。

## Elevation & Depth

常驻表面主要靠白底、灰底和细线建立层次，卡片无投影。下拉、提示与对话框使用柔和阴影；“回到最新回答”按钮使用较浅的浮层阴影，以表明它悬浮于内容上。准确阴影值保存在 `.impeccable/design.json` 的 `extensions.shadows`，与 CSS 对应。

**The Quiet Surface Rule.** 常驻内容面板用底色与边框分层，明显阴影留给浮层。

状态过渡通常为 160ms，导航抽屉为 220ms。尊重 `prefers-reduced-motion`：停用平滑滚动，并把过渡与动画缩短到 0.01ms。

## Shapes

控件、导航、引用入口采用 `control` 圆角，卡片、问答面板与对话框采用 `surface` 圆角。标签使用 `tag`，回答内联代码使用 `inline-code`。边框通常为 1px；圆点仅用于导航和流式状态标记，不把所有按钮改成胶囊形。

## Components

### Buttons

主按钮实心绿，次按钮透明底配结构线；危险按钮以红字和浅红边起步，悬停后转为实心红。默认最小高度 36px，小号 30px，大号 40px。链接按钮保留轻量文字形态，悬停增加下划线。禁用状态使用灰色，并保留禁用语义。

所有可聚焦控件共享可见焦点（2px 行动绿外框，偏移 2px）；输入框同时有专属的边框反馈。

### Chips

状态标签高 24px，浅底、同语义文字与细边。绿色表达可读或成功，赭色表达警告，红色表达错误，灰色表达普通状态；文字必须能独立说明状态。

### Cards / Containers

白底、结构线和 `surface` 圆角是共同基底。Element Plus 卡片 body 默认内边距 18px；列表容器可以让表格铺满内部，不重复套盒。表头用浅区块灰，行之间只保留轻量横线，行悬停轻微变色。

### Inputs / Fields

输入和选择器白底，使用内描边表达边界，最小高度 36px。悬停加深边线；聚焦用行动绿内描边与浅绿阴影。错误信息贴近字段；问答输入区在容器获得焦点时变绿边，不让输入行为触发页面跳动。

### Navigation

白色侧栏按工作台、知识资产、管理、个人分组。导航项高 42px，默认灰字，悬停浅灰底，当前项浅绿底、绿字与右侧绿点，配合 `aria-current`。移动端通过顶栏按钮打开抽屉，遮罩可关闭导航。

### 回答与引用

回答使用安全 Markdown 排版，标题、列表、引用、代码和表格保持各自层级。原始 HTML 不执行，外链带独立窗口安全属性；代码和表格各自滚动。

引用入口是完整可点击的白色细边按钮，含序号、文档标题，以及可用的章节和页码；悬停变为浅绿底。桌面显示“查看原文”，手机隐藏这一尾部文字以给标题留空间，整行仍可点击。缺少文档标识时禁用入口。预览复用公共对话框，加载、失败重试、文本/Markdown/PDF 与不支持类型均有对应呈现。

## Do's and Don'ts

### Do:

- Do 使用白色工作表面、浅灰画布与绿色行动色，并复用现有 CSS token。
- Do 让回答正文、来源入口和按需展开的检索详情保持清楚的阅读顺序。
- Do 让键盘焦点可见，状态同时有文字反馈，小屏内容在容器内换行或滚动。
- Do 在空状态说明当前情况并给出下一步，保留真实的加载、错误与权限反馈。

### Don't:

- Don't 恢复纸色背景、深色档案导航、朱砂装饰或衬线大标题。
- Don't 用大面积强调色、常驻重阴影或多层嵌套卡片挤占阅读空间。
- Don't 让流式增量把正在上翻阅读的用户强制带回底部。
- Don't 把示例数据、测试截图中的耗时或模型内容当作真实业务结论。
