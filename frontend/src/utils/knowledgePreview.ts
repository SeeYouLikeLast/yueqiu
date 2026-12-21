/**
 * 知识引用 → 文档原文定位的纯函数。
 *
 * 后端引用条目（AgentKnowledgeCitation）只有章节路径和 160 字摘录，没有 chunk_id：
 * 定位时先按 sectionPath 精确匹配章节，再在章节正文里按摘录找高亮区间；
 * 语料重建后章节路径若发生变化，退化为「全文里按摘录找第一次出现的位置」。
 */

export type KnowledgeCitationLike = {
  refId?: string
  entityId?: string
  docTitle?: string
  sectionPath?: string[] | null
  excerpt?: string | null
  sourceFile?: string | null
}

export type KnowledgeDocumentSection = {
  chunkNo: number
  clauseName: string
  sectionPath: string[]
  content: string
}

export type KnowledgeDocument = {
  docCode: string
  title: string
  docType: string
  sourceFile: string
  sections: KnowledgeDocumentSection[]
}

export type ExcerptRange = {
  start: number
  end: number
}

export type CitationSectionMatch = {
  section: KnowledgeDocumentSection
  range: ExcerptRange | null
}

function collapseWhitespace(value: string): string {
  return value.replace(/\s+/g, ' ').trim()
}

function normalizePath(path?: readonly string[] | null): string[] {
  return (path || []).map((part) => collapseWhitespace(String(part ?? ''))).filter(Boolean)
}

/**
 * 摘录清洗：后端摘录是「空白折叠后截断 160 字 + 省略号」，
 * 去掉末尾省略号并再次折叠空白，才能与原文折叠后的文本对齐。
 */
export function cleanExcerpt(excerpt?: string | null): string {
  return collapseWhitespace(String(excerpt || '')).replace(/…+$/u, '').trim()
}

/** 把正文折叠空白的同时记录每个规范化字符在原文里的下标，用于把命中区间映射回原文。 */
function normalizeWithIndex(content: string): { text: string; indexes: number[] } {
  let text = ''
  const indexes: number[] = []
  let pendingSpaceAt = -1
  for (let i = 0; i < content.length; i += 1) {
    const ch = content[i]
    if (/\s/.test(ch)) {
      if (text.length && pendingSpaceAt < 0) pendingSpaceAt = i
      continue
    }
    if (pendingSpaceAt >= 0) {
      text += ' '
      indexes.push(pendingSpaceAt)
      pendingSpaceAt = -1
    }
    text += ch
    indexes.push(i)
  }
  return { text, indexes }
}

/**
 * 在章节正文里找摘录对应的原文区间（原文下标，[start, end)）。
 * 摘录可能被后端截断在词中间，所以整段找不到时依次退到前 24 字、前 12 字定位。
 */
export function findExcerptRange(content: string, excerpt?: string | null): ExcerptRange | null {
  const needle = cleanExcerpt(excerpt)
  if (!content || needle.length < 4) return null
  const { text, indexes } = normalizeWithIndex(content)
  let at = text.indexOf(needle)
  let length = needle.length
  if (at < 0 && needle.length > 24) {
    at = text.indexOf(needle.slice(0, 24))
    length = 24
  }
  if (at < 0 && needle.length > 12) {
    at = text.indexOf(needle.slice(0, 12))
    length = 12
  }
  if (at < 0) return null
  return { start: indexes[at], end: indexes[at + length - 1] + 1 }
}

function samePath(left?: readonly string[] | null, right?: readonly string[] | null): boolean {
  const a = normalizePath(left)
  const b = normalizePath(right)
  return a.length === b.length && a.every((part, index) => part === b[index])
}

/**
 * 找到引用对应的章节与高亮区间。
 *
 * 同一 sectionPath 可能对应多个父块（超长章节被切成多段），所以路径命中后还要用摘录
 * 在这些块里挑出真正被引用的那一块；全都对不上摘录才退回第一块并只高亮章节。
 */
export function findCitationSection(
  sections: readonly KnowledgeDocumentSection[] | null | undefined,
  citation: KnowledgeCitationLike | null | undefined
): CitationSectionMatch | null {
  if (!Array.isArray(sections) || !sections.length || !citation) return null
  const targetPath = normalizePath(citation.sectionPath)
  if (targetPath.length) {
    const candidates = sections.filter((section) => samePath(section.sectionPath, targetPath))
    if (candidates.length) {
      for (const section of candidates) {
        const range = findExcerptRange(section.content, citation.excerpt)
        if (range) return { section, range }
      }
      return { section: candidates[0], range: null }
    }
  }
  // 章节路径对不上（例如语料重建后标题微调）：全文里按摘录再找一次。
  if (cleanExcerpt(citation.excerpt).length < 12) return null
  for (const section of sections) {
    const range = findExcerptRange(section.content, citation.excerpt)
    if (range) return { section, range }
  }
  return null
}

/** 把接口返回的文档结构补齐成稳定类型，避免后端字段缺失时模板渲染报错。 */
export function normalizeKnowledgeDocument(raw: Partial<KnowledgeDocument> | null | undefined): KnowledgeDocument {
  const sections = Array.isArray(raw?.sections)
    ? raw!.sections.map((section) => ({
        chunkNo: Number.isFinite(Number(section?.chunkNo)) ? Number(section.chunkNo) : 0,
        clauseName: String(section?.clauseName || ''),
        sectionPath: Array.isArray(section?.sectionPath) ? section.sectionPath.map((part) => String(part)) : [],
        content: String(section?.content || '')
      }))
    : []
  return {
    docCode: String(raw?.docCode || ''),
    title: String(raw?.title || ''),
    docType: String(raw?.docType || ''),
    sourceFile: String(raw?.sourceFile || ''),
    sections
  }
}

/** 按高亮区间把一节正文切成三段，供模板渲染 <mark>；无区间时返回整段原文。 */
export function splitSectionContent(
  content: string,
  range: ExcerptRange | null | undefined
): Array<{ key: string; text: string; marked: boolean }> {
  if (!range || range.start < 0 || range.end > content.length || range.end <= range.start) {
    return [{ key: 'all', text: content, marked: false }]
  }
  const parts: Array<{ key: string; text: string; marked: boolean }> = []
  if (range.start > 0) parts.push({ key: 'pre', text: content.slice(0, range.start), marked: false })
  parts.push({ key: 'mark', text: content.slice(range.start, range.end), marked: true })
  if (range.end < content.length) parts.push({ key: 'post', text: content.slice(range.end), marked: false })
  return parts
}
