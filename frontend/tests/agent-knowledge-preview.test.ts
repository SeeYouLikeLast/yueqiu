import { describe, expect, it } from 'vitest'
import {
  cleanExcerpt,
  findCitationSection,
  findExcerptRange,
  normalizeKnowledgeDocument,
  splitSectionContent,
  type KnowledgeDocumentSection
} from '../src/utils/knowledgePreview'

const sections: KnowledgeDocumentSection[] = [
  {
    chunkNo: 1,
    clauseName: '5.1 质保范围与期限',
    sectionPath: ['5 质量保证', '5.1 质保范围与期限'],
    content: '自购买方签收之日起计算质保期。质保期内，因商品自身设计、材料或工艺缺陷导致的故障，销售方按约定提供维修、换新或补发服务。'
  },
  {
    chunkNo: 2,
    clauseName: '10.5 质保多久，哪些情况不保？',
    sectionPath: ['10 常见问题答复口径', '10.5 质保多久，哪些情况不保？'],
    content: '本商品质保期为：自签收之日起 3 个月（仅限非人为损坏），仅覆盖非人为的设计、材料、工艺缺陷。碰撞、超限使用、自行改装、高温存放与正常磨损均不在质保范围。'
  },
  {
    chunkNo: 3,
    clauseName: '10.5 质保多久，哪些情况不保？',
    sectionPath: ['10 常见问题答复口径', '10.5 质保多久，哪些情况不保？'],
    content: '（续）超过 15 日但在质保期内的，仅提供维修或换新服务，不再支持退货。'
  }
]

describe('knowledge preview citation locating', () => {
  it('cleans trailing ellipsis and collapses whitespace in excerpts', () => {
    expect(cleanExcerpt('本商品质保期为：自签收之日起 3 个月（仅限非人为损坏）…')).toBe('本商品质保期为：自签收之日起 3 个月（仅限非人为损坏）')
    expect(cleanExcerpt('a\n  b\u3000c')).toBe('a b c')
  })

  it('maps a whitespace-normalized excerpt back to raw content offsets', () => {
    const content = '第一条 本商品质保期为：\n  自签收之日起 3 个月（仅限非人为损坏），仅覆盖设计缺陷。'
    const range = findExcerptRange(content, '第一条 本商品质保期为： 自签收之日起 3 个月（仅限非人为损坏）…')
    expect(range).not.toBeNull()
    expect(content.slice(range!.start, range!.end)).toBe('第一条 本商品质保期为：\n  自签收之日起 3 个月（仅限非人为损坏）')
  })

  it('falls back to a shorter prefix when the excerpt was truncated mid-sentence', () => {
    const content = '前言很长很长。本商品质保期为自签收之日起 3 个月，仅限非人为损坏，超限使用不在质保范围。'
    const range = findExcerptRange(content, '本商品质保期为自签收之日起 3 个月，仅限非人为损坏，超限使用不在质保范')
    expect(range).not.toBeNull()
    expect(content.slice(range!.start, range!.end)).toContain('本商品质保期为自签收之日起 3 个月')
  })

  it('locates the exact section path and prefers the chunk containing the excerpt', () => {
    const match = findCitationSection(sections, {
      sectionPath: ['10 常见问题答复口径', '10.5 质保多久，哪些情况不保？'],
      excerpt: '本商品质保期为：自签收之日起 3 个月（仅限非人为损坏），仅覆盖非人为的设计、材料、工艺缺陷…'
    })
    expect(match?.section.chunkNo).toBe(2)
    expect(match?.range).not.toBeNull()
    expect(sections[1].content.slice(match!.range!.start, match!.range!.end))
      .toBe('本商品质保期为：自签收之日起 3 个月（仅限非人为损坏），仅覆盖非人为的设计、材料、工艺缺陷')
  })

  it('can pick the second chunk when a long section was split into several parents', () => {
    const match = findCitationSection(sections, {
      sectionPath: ['10 常见问题答复口径', '10.5 质保多久，哪些情况不保？'],
      excerpt: '超过 15 日但在质保期内的，仅提供维修或换新服务，不再支持退货…'
    })
    expect(match?.section.chunkNo).toBe(3)
    expect(match?.range).not.toBeNull()
  })

  it('falls back to searching the whole document by excerpt when section paths changed', () => {
    const match = findCitationSection(sections, {
      sectionPath: ['旧版目录', '已经改名的章节'],
      excerpt: '自购买方签收之日起计算质保期。质保期内，因商品自身设计、材料或工艺缺陷导致的故障…'
    })
    expect(match?.section.chunkNo).toBe(1)
    expect(match?.range).not.toBeNull()
  })

  it('returns null instead of guessing when nothing matches', () => {
    expect(findCitationSection(sections, { sectionPath: ['不存在'], excerpt: '完全不相干的短句' })).toBeNull()
    expect(findCitationSection([], { sectionPath: ['x'], excerpt: '任意足够长的摘录文本内容' })).toBeNull()
  })

  it('splits content around the highlight range and keeps the rest intact', () => {
    const parts = splitSectionContent('前面的文字。高亮摘录。后面的文字。', { start: 6, end: 11 })
    expect(parts.map((part) => [part.key, part.marked, part.text])).toEqual([
      ['pre', false, '前面的文字。'],
      ['mark', true, '高亮摘录。'],
      ['post', false, '后面的文字。']
    ])
    expect(splitSectionContent('整段原文', null)).toEqual([{ key: 'all', text: '整段原文', marked: false }])
  })

  it('normalizes missing document fields safely', () => {
    const document = normalizeKnowledgeDocument({
      docCode: 'EQ-0001',
      title: '轻羽 5U 新手羽毛球拍',
      sections: [{ chunkNo: 1, clauseName: '1.1 条款构成', sectionPath: ['1 总则'], content: '正文' }]
    })
    expect(document.docType).toBe('')
    expect(document.sourceFile).toBe('')
    expect(document.sections).toHaveLength(1)
    expect(document.sections[0].sectionPath).toEqual(['1 总则'])
    expect(normalizeKnowledgeDocument(null).sections).toEqual([])
  })
})
