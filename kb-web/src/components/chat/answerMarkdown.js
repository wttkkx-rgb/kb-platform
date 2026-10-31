import MarkdownIt from 'markdown-it'

const markdown = new MarkdownIt({ html: false, linkify: true, breaks: false })

// 模型输出只作为 Markdown 文本；沿用解析器的协议检查，外链隔离 opener。
const renderLinkOpen = markdown.renderer.rules.link_open
markdown.renderer.rules.link_open = (tokens, index, options, env, renderer) => {
  tokens[index].attrSet('target', '_blank')
  tokens[index].attrSet('rel', 'noopener noreferrer')
  return renderLinkOpen
    ? renderLinkOpen(tokens, index, options, env, renderer)
    : renderer.renderToken(tokens, index, options)
}

markdown.renderer.rules.table_open = () =>
  '<div class="answer-table-scroll" tabindex="0" role="region" aria-label="回答表格"><table>\n'
markdown.renderer.rules.table_close = () => '</table></div>\n'

export function renderAnswerMarkdown(content) {
  return markdown.render(content || '')
}
