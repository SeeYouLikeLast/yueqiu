import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

const app = readFileSync(new URL('../src/App.vue', import.meta.url), 'utf8')
const css = readFileSync(new URL('../src/styles.css', import.meta.url), 'utf8')
const modal = readFileSync(new URL('../src/components/AgentKnowledgeDocumentModal.vue', import.meta.url), 'utf8')
const util = readFileSync(new URL('../src/utils/knowledgePreview.ts', import.meta.url), 'utf8')

test('welcome keeps four questions with equipment recommendation first; warranty is a post-recommendation follow-up', () => {
  const match = app.match(/const INITIAL_AGENT_QUICK_REPLIES = \[([^\]]+)\]/)
  assert.ok(match, 'missing INITIAL_AGENT_QUICK_REPLIES')
  const items = [...match[1].matchAll(/'([^']+)'/g)].map((item) => item[1])
  assert.equal(items[0], '推荐新手装备')
  assert.equal(items.length, 4, '首屏只保留四条常见问题')
  assert.equal(items.some((item) => /质保|保修/.test(item)), false, '质保问题不应出现在首屏')
  assert.match(app, /agentQuickReplies\.value\.slice\(0, 4\)/)
  // 推荐出装备后，追问列表里提供「这款装备质保多久？」，点击即带指针追问所推荐产品。
  assert.match(app, /replies\.push\('帮我按预算筛装备', '这款装备质保多久？', '这几件适合新手吗'\)/)
  const question = '这款装备质保多久？'
  // 该问句必须能命中后端资料路由：资料词 + 疑问词 + 指代词，且不含任何强推荐词。
  const recommendWords = ['推荐', '附近', '约球', '组局', '搭子', '球局', '订场', '预订', '预约场地', '买一个', '买一', '买双', '找一', '筛选', '换个', '换一个', '更近', '便宜点', '预算', '有什么好', '有没有场地', '帮我找', '帮我选']
  assert.equal(recommendWords.filter((word) => question.includes(word)).length, 0)
  assert.match(question, /质保|保修/)
  assert.match(question, /多久|吗|多少|怎么/)
  assert.match(question, /这款/)
})

test('knowledge quick questions are sent as free text instead of a controlled business command', () => {
  assert.match(app, /function agentQuickReplyAsksKnowledge\(reply: string\)/)
  assert.match(app, /const command = isKnowledgeQuestion \? undefined : agentCommandForQuickReply\(reply, sportCodes\)/)
  assert.match(app, /if \(agentQuickReplyAsksKnowledge\(reply\)\) return false/)
})

test('inline citation chips and citation source items both open the document preview', () => {
  assert.match(app, /function openAgentCitationByRef\(message: AgentMessage, refId: string\)/)
  assert.match(app, /function openAgentCitation\(message: AgentMessage, citation: AgentKnowledgeCitation\)/)
  assert.match(app, /openAgentCitationByRef\(message, refId\)/)
  assert.match(app, /@click="openAgentCitation\(item, citation\)"/)
  assert.match(app, /@keydown\.enter\.prevent="openAgentCitation\(item, citation\)"/)
  assert.match(app, /<AgentKnowledgeDocumentModal[\s\S]*?:citation="agentKnowledgePreview\.citation"/)
  assert.match(app, /class="agent-citation-open">查看原文</)
  assert.doesNotMatch(app, /activeAgentCitation/)
})

test('document preview modal loads the full document endpoint and locates the cited section', () => {
  assert.match(modal, /\/agent\/knowledge\/documents\/\$\{encodeURIComponent\(docCode\.value\)\}/)
  assert.match(modal, /findCitationSection\(doc\.sections, props\.citation\)/)
  assert.match(modal, /querySelector<HTMLElement>\(`\[data-chunk-no="\$\{match\.section\.chunkNo\}"\]`\)/)
  assert.match(modal, /container\.scrollTop = Math\.max\(0, offset\)/)
  assert.match(modal, /<mark v-if="part\.marked">/)
  assert.match(modal, /已定位到引用原文/)
  assert.match(modal, /未能在全文中定位引用段落，已展示完整文档/)
  assert.match(modal, /event\.key === 'Escape'/)
  assert.match(util, /export function findCitationSection/)
  assert.match(util, /export function splitSectionContent/)
})

test('citation items advertise that they are clickable', () => {
  assert.match(css, /\.agent-citation-item\s*\{[^}]*cursor:\s*pointer\s*;/)
  assert.match(css, /\.agent-citation-item:hover,\s*\.agent-citation-item:focus-visible/)
  assert.match(css, /\.agent-citation-open\s*\{[^}]*white-space:\s*nowrap\s*;/)
})
