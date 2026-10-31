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

.answer-markdown :deep(> :first-child) { margin-top: 0; }
.answer-markdown :deep(> :last-child) { margin-bottom: 0; }
.answer-markdown :deep(h1),
.answer-markdown :deep(h2),
.answer-markdown :deep(h3),
.answer-markdown :deep(h4),
.answer-markdown :deep(h5),
.answer-markdown :deep(h6) {
  margin: 24px 0 10px;
  font-family: var(--font-ui);
  font-weight: 600;
  line-height: 1.5;
}
.answer-markdown :deep(h1) { font-size: 23px; }
.answer-markdown :deep(h2) { font-size: 20px; }
.answer-markdown :deep(h3) { font-size: 17px; }
.answer-markdown :deep(h4),
.answer-markdown :deep(h5),
.answer-markdown :deep(h6) { font-size: 15px; }
.answer-markdown :deep(p) { margin: 10px 0; }
.answer-markdown :deep(ul),
.answer-markdown :deep(ol) { margin: 10px 0; padding-left: 24px; }
.answer-markdown :deep(li) { margin: 4px 0; }
.answer-markdown :deep(blockquote) {
  margin: 16px 0;
  padding: 12px 16px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--paper-soft);
  color: var(--ink-2);
}
.answer-markdown :deep(.answer-table-scroll) {
  max-width: 100%;
  margin: 16px 0;
  overflow-x: auto;
  border: 1px solid var(--line);
  border-radius: var(--radius);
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
  border-bottom: 1px solid var(--line);
  text-align: left;
  vertical-align: top;
}
.answer-markdown :deep(th) { background: var(--paper-soft); font-weight: 600; }
.answer-markdown :deep(tr:last-child td) { border-bottom: 0; }
.answer-markdown :deep(code) {
  padding: 2px 5px;
  border-radius: 4px;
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
  border-radius: var(--radius);
  background: var(--paper-soft);
  line-height: 1.7;
  overflow-wrap: normal;
}
.answer-markdown :deep(pre code) { padding: 0; background: transparent; }
.answer-markdown :deep(a) { color: var(--pine); text-underline-offset: 3px; }
.answer-markdown :deep(a:hover) { color: var(--pine-dark); }
.answer-markdown :deep(img) { max-width: 100%; height: auto; }
.answer-markdown :deep(hr) { margin: 20px 0; border: 0; border-top: 1px solid var(--line); }
</style>
