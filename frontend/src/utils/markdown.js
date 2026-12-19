import { marked } from 'marked'
import DOMPurify from 'dompurify'

// 模型输出的 Markdown 转成 HTML，并做 XSS 过滤（模型输出同样属于不可信内容）
export function renderMarkdown(text) {
  return DOMPurify.sanitize(marked.parse(text || ''))
}
