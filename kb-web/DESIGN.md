---
name: 企业知识库
description: 明净石印工作台：中性冷灰石膏画布、实底白纸面板配 1px 结构细线、深炭黑主行动与沉稳普鲁士蓝焦距
colors:
  obsidian: "#111827"
  obsidian-soft: "#1f2937"
  pine: "#1e40af"
  pine-dark: "#1e3a8a"
  pine-bright: "#2563eb"
  pine-soft: "#eff6ff"
  pine-tint: "#dbeafe"
  pine-border: "#bfdbfe"
  emerald: "#047857"
  emerald-bright: "#059669"
  emerald-soft: "#ecfdf5"
  emerald-border: "#a7f3d0"
  paper: "#f4f5f7"
  paper-soft: "#f8f9fb"
  rail-bg: "#fafbfc"
  surface: "#ffffff"
  surface-strong: "#ffffff"
  sunken: "#e9ecf1"
  ink: "#111827"
  ink-2: "#374151"
  ink-3: "#4b5563"
  line: "#e2e5ea"
  line-soft: "#edf0f3"
  line-strong: "#cfd5df"
  scroll-thumb-hover: "#8a94a6"
  teal: "#0369a1"
  indigo: "#1e40af"
  coral: "#b91c1c"
  gold: "#b45309"
  gold-soft: "#fffbeb"
  gold-border: "#fde68a"
  danger: "#dc2626"
  danger-soft: "#fef2f2"
  danger-border: "#fecaca"
typography:
  headline:
    fontFamily: "-apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Microsoft YaHei', 'Noto Sans SC', sans-serif"
    fontSize: "26px"
    fontWeight: 600
    lineHeight: 1.25
    letterSpacing: "-0.02em"
  title:
    fontFamily: "-apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Microsoft YaHei', 'Noto Sans SC', sans-serif"
    fontSize: "24px"
    fontWeight: 600
    lineHeight: 1.25
    letterSpacing: "-0.015em"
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
    fontSize: "13px"
    fontWeight: 600
  score:
    fontFamily: "-apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Microsoft YaHei', 'Noto Sans SC', sans-serif"
    fontSize: "13px"
rounded:
  inline-code: "6px"
  tag: "6px"
  control: "8px"
  surface: "10px"
  hero: "12px"
spacing:
  xs: "4px"
  sm: "8px"
  md: "12px"
  base: "16px"
  lg: "24px"
  xl: "32px"
components:
  button-primary:
    backgroundColor: "{colors.obsidian}"
    textColor: "{colors.surface-strong}"
    rounded: "{rounded.control}"
    padding: "8px 16px"
    height: "36px"
  button-primary-hover:
    backgroundColor: "{colors.obsidian-soft}"
    textColor: "{colors.surface-strong}"
  button-secondary:
    backgroundColor: "{colors.surface-strong}"
    textColor: "{colors.ink-2}"
    rounded: "{rounded.control}"
    padding: "8px 16px"
    height: "36px"
  input:
    backgroundColor: "{colors.surface-strong}"
    textColor: "{colors.ink}"
    rounded: "{rounded.control}"
    height: "36px"
  nav-active:
    backgroundColor: "{colors.pine-soft}"
    textColor: "{colors.pine}"
    rounded: "{rounded.control}"
    padding: "0 10px"
    height: "38px"
  tag-primary:
    backgroundColor: "{colors.pine-soft}"
    textColor: "{colors.pine}"
    typography: "{typography.label}"
    rounded: "{rounded.tag}"
    padding: "0 9px"
    height: "24px"
  card:
    backgroundColor: "{colors.surface}"
    rounded: "{rounded.surface}"
  citation:
    backgroundColor: "{colors.paper-soft}"
    textColor: "{colors.ink}"
    rounded: "8px"
    padding: "11px 14px"
---

# Design System: 企业知识库

## Overview

**Creative North Star: "明净石印 · Architectural Ink & Stone"**

去除了泛用毛玻璃、紫色霓虹光晕与嵌套圆角卡片笼框。以冷中性石灰画布（`#f4f5f7`）与贴边固定导览栏（`#fafbfc`）为建筑基底，所有内容承载在克制 `1px` 结构细线（`#e2e5ea`）界定的实底纯白纸页上；主交互采用深炭黑（`#111827`），辅以单一沉稳普鲁士蓝（`#1e40af`）界定焦距与引文入口，以纯粹版式层级、留白节奏与等宽数字（`tabular-nums`）呈现可信的制度档案质感。
