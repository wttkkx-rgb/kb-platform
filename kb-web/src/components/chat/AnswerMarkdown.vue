<script setup>
import { computed } from 'vue'
import { renderAnswerMarkdown } from './answerMarkdown'

const props = defineProps({ content: { type: String, default: '' } })
const rendered = computed(() => renderAnswerMarkdown(props.content))
</script>

<template>
  <div class="answer-markdown" v-html="rendered" />
</template>

<style scoped>
.answer-markdown {
  min-width: 0;
  color: var(--ink);
  font-size: 15px;
  line-height: 1.85;
  overflow-wrap: anywhere;
}

.answer-markdown :deep(> :first-child) {
  margin-top: 0;
}

.answer-markdown :deep(> :last-child) {
  margin-bottom: 0;
}

.answer-markdown :deep(h1),
.answer-markdown :deep(h2),
.answer-markdown :deep(h3),
.answer-markdown :deep(h4),
.answer-markdown :deep(h5),
.answer-markdown :deep(h6) {
  margin: 24px 0 10px;
  color: var(--ink);
  font-family: var(--font-ui);
  font-weight: 600;
  line-height: 1.45;
  letter-spacing: -0.01em;
}

.answer-markdown :deep(h1) {
  font-size: 22px;
  padding-bottom: 6px;
  border-bottom: 1px solid var(--line-soft);
}

.answer-markdown :deep(h2) {
  font-size: 19px;
}

.answer-markdown :deep(h3) {
  font-size: 16.5px;
}

.answer-markdown :deep(h4),
.answer-markdown :deep(h5),
.answer-markdown :deep(h6) {
  font-size: 15px;
}

.answer-markdown :deep(p) {
  margin: 10px 0;
}

.answer-markdown :deep(ul),
.answer-markdown :deep(ol) {
  margin: 10px 0;
  padding-left: 24px;
}

.answer-markdown :deep(li) {
  margin: 5px 0;
}

.answer-markdown :deep(li::marker) {
  color: var(--pine);
}

.answer-markdown :deep(blockquote) {
  margin: 16px 0;
  padding: 12px 16px;
  border: 1px solid var(--pine-border);
  border-radius: 10px;
  background: var(--pine-soft);
  color: var(--ink-2);
}

.answer-markdown :deep(.answer-table-scroll) {
  max-width: 100%;
  margin: 16px 0;
  overflow-x: auto;
  border: 1px solid var(--line);
  border-radius: 10px;
}

.answer-markdown :deep(table) {
  width: 100%;
  border-collapse: collapse;
  font-size: 14px;
  line-height: 1.7;
}

.answer-markdown :deep(th),
.answer-markdown :deep(td) {
  min-width: 100px;
  padding: 9px 14px;
  border-bottom: 1px solid var(--line-soft);
  text-align: left;
  vertical-align: top;
}

.answer-markdown :deep(th) {
  background: var(--paper-soft);
  color: var(--ink);
  font-weight: 600;
}

.answer-markdown :deep(tbody tr:hover td) {
  background: #f8fbf9;
}

.answer-markdown :deep(tr:last-child td) {
  border-bottom: 0;
}

.answer-markdown :deep(code) {
  padding: 2px 6px;
  border: 1px solid var(--line-soft);
  border-radius: 6px;
  background: var(--paper-soft);
  font-family: var(--font-mono);
  font-size: 0.88em;
}

.answer-markdown :deep(pre) {
  max-width: 100%;
  margin: 16px 0;
  padding: 14px 16px;
  overflow: auto;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: #f4f7f9;
  line-height: 1.7;
  overflow-wrap: normal;
}

.answer-markdown :deep(pre code) {
  padding: 0;
  border: 0;
  background: transparent;
}

.answer-markdown :deep(a) {
  color: var(--pine);
  text-decoration: underline;
  text-decoration-color: var(--pine-border);
  text-underline-offset: 3px;
}

.answer-markdown :deep(a:hover) {
  color: var(--pine-dark);
  text-decoration-color: var(--pine-dark);
}

.answer-markdown :deep(img) {
  max-width: 100%;
  height: auto;
  border-radius: 10px;
}

.answer-markdown :deep(hr) {
  margin: 20px 0;
  border: 0;
  border-top: 1px solid var(--line-soft);
}
</style>
