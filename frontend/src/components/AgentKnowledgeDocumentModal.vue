<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { FileText, MapPin, X } from 'lucide-vue-next'
import { api, ApiError } from '../api/client'
import {
  findCitationSection,
  normalizeKnowledgeDocument,
  splitSectionContent,
  type ExcerptRange,
  type KnowledgeCitationLike,
  type KnowledgeDocument,
  type KnowledgeDocumentSection
} from '../utils/knowledgePreview'

/**
 * 引用原文预览弹层：打开时按文档编码拉全文，滚到引用章节并高亮摘录。
 * 文档内容随语料重建更新，这里不缓存正文；加载失败给出可重试提示，不影响会话。
 */
const props = defineProps<{ citation: KnowledgeCitationLike }>()
const emit = defineEmits<{ (event: 'close'): void }>()

const loading = ref(true)
const error = ref('')
const document = ref<KnowledgeDocument | null>(null)
const body = ref<HTMLElement | null>(null)
const closeButton = ref<HTMLButtonElement | null>(null)
const locatedChunkNo = ref<number | null>(null)
const locatedRange = ref<ExcerptRange | null>(null)
const locateStatus = ref<'exact' | 'section' | 'missed' | ''>('')

const docCode = computed(() => String(props.citation.entityId || '').trim().toUpperCase())
const title = computed(() => document.value?.title || props.citation.docTitle || docCode.value || '资料原文')
const sectionPathText = computed(() => (props.citation.sectionPath || []).filter(Boolean).join(' › '))

async function loadDocument() {
  loading.value = true
  error.value = ''
  document.value = null
  locatedChunkNo.value = null
  locatedRange.value = null
  locateStatus.value = ''
  if (!docCode.value) {
    loading.value = false
    error.value = '这条引用没有关联的文档'
    return
  }
  try {
    const result = await api<KnowledgeDocument>(`/agent/knowledge/documents/${encodeURIComponent(docCode.value)}`)
    document.value = normalizeKnowledgeDocument(result)
  } catch (err) {
    error.value = err instanceof ApiError ? err.message : '文档加载失败，请稍后重试'
  } finally {
    loading.value = false
  }
  if (!document.value) return
  await nextTick()
  locateCitation()
}

function locateCitation() {
  const doc = document.value
  if (!doc) return
  const match = findCitationSection(doc.sections, props.citation)
  if (!match) {
    locateStatus.value = 'missed'
    return
  }
  locatedChunkNo.value = match.section.chunkNo
  locatedRange.value = match.range
  locateStatus.value = match.range ? 'exact' : 'section'
  void nextTick(() => {
    const container = body.value
    if (!container) return
    const target = container.querySelector<HTMLElement>(`[data-chunk-no="${match.section.chunkNo}"]`)
    if (!target) return
    const offset = target.getBoundingClientRect().top - container.getBoundingClientRect().top + container.scrollTop - 14
    container.scrollTop = Math.max(0, offset)
  })
}

function sectionParts(section: KnowledgeDocumentSection) {
  return splitSectionContent(section.content, section.chunkNo === locatedChunkNo.value ? locatedRange.value : null)
}

function isLocated(section: KnowledgeDocumentSection) {
  return section.chunkNo === locatedChunkNo.value
}

function handleKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') emit('close')
}

onMounted(() => {
  window.addEventListener('keydown', handleKeydown)
  closeButton.value?.focus()
  void loadDocument()
})

onBeforeUnmount(() => window.removeEventListener('keydown', handleKeydown))
</script>

<template>
  <div class="agent-doc-mask" role="presentation" @click.self="emit('close')">
    <section class="agent-doc-modal" role="dialog" aria-modal="true" aria-labelledby="agent-doc-title">
      <header class="agent-doc-head">
        <div class="agent-doc-head-main">
          <span class="agent-doc-eyebrow"><FileText :size="13" /> 资料原文{{ citation.refId ? ` · ${citation.refId}` : '' }}</span>
          <h3 id="agent-doc-title">{{ title }}</h3>
          <p v-if="docCode || sectionPathText" class="agent-doc-sub">
            <span v-if="docCode">{{ docCode }}</span>
            <span v-if="sectionPathText" class="agent-doc-path">{{ sectionPathText }}</span>
          </p>
        </div>
        <button ref="closeButton" type="button" class="agent-doc-close" aria-label="关闭文档预览" @click="emit('close')">
          <X :size="18" />
        </button>
      </header>

      <div v-if="!loading && !error && locateStatus" class="agent-doc-status" :class="{ 'is-missed': locateStatus === 'missed' }">
        <MapPin :size="13" />
        <span v-if="locateStatus === 'exact'">已定位到引用原文</span>
        <span v-else-if="locateStatus === 'section'">已定位到引用章节</span>
        <span v-else>未能在全文中定位引用段落，已展示完整文档</span>
      </div>

      <div ref="body" class="agent-doc-body">
        <div v-if="loading" class="agent-doc-state">正在打开文档…</div>
        <div v-else-if="error" class="agent-doc-state error">
          <p>{{ error }}</p>
          <button type="button" @click="loadDocument">重试</button>
        </div>
        <template v-else-if="document">
          <p v-if="!document.sections.length" class="agent-doc-state">这份文档暂无正文</p>
          <section
            v-for="section in document.sections"
            :key="section.chunkNo"
            :data-chunk-no="section.chunkNo"
            class="agent-doc-section"
            :class="{ 'is-located': isLocated(section) }"
          >
            <h4>{{ section.clauseName }}</h4>
            <p class="agent-doc-text"><template v-for="part in sectionParts(section)" :key="part.key"><mark v-if="part.marked">{{ part.text }}</mark><template v-else>{{ part.text }}</template></template></p>
          </section>
          <footer v-if="document.sourceFile" class="agent-doc-foot">来源文件：{{ document.sourceFile }}</footer>
        </template>
      </div>
    </section>
  </div>
</template>

<style scoped>
.agent-doc-mask {
  position: fixed;
  inset: 0;
  z-index: 40;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 16px;
  background: rgba(23, 33, 27, 0.36);
}

.agent-doc-modal {
  display: grid;
  grid-template-rows: auto auto minmax(0, 1fr);
  width: min(100%, 560px);
  max-height: min(calc(100dvh - 48px), 760px);
  overflow: hidden;
  border: 1px solid #dfe8dc;
  border-radius: 14px;
  background: #ffffff;
  box-shadow: 0 20px 48px rgba(20, 36, 27, 0.24);
}

.agent-doc-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  padding: 14px 14px 10px;
  border-bottom: 1px solid #edf3ed;
}

.agent-doc-head-main {
  min-width: 0;
}

.agent-doc-eyebrow {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: #15845f;
  font-size: 12px;
  font-weight: 700;
}

.agent-doc-head h3 {
  margin: 4px 0 0;
  color: #10251d;
  font-size: 16px;
  line-height: 1.35;
  overflow-wrap: anywhere;
}

.agent-doc-sub {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 8px;
  margin: 4px 0 0;
  color: #6d786f;
  font-size: 12px;
  line-height: 1.45;
  overflow-wrap: anywhere;
}

.agent-doc-path {
  color: #15845f;
}

.agent-doc-close {
  flex: 0 0 auto;
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  padding: 0;
  border: 1px solid #e1ebe2;
  border-radius: 50%;
  background: #f6faf7;
  color: #3c4a41;
  cursor: pointer;
}

.agent-doc-status {
  display: flex;
  align-items: center;
  gap: 5px;
  padding: 7px 14px;
  border-bottom: 1px solid #edf3ed;
  background: #f2fbf6;
  color: #15845f;
  font-size: 12px;
  font-weight: 600;
}

.agent-doc-status.is-missed {
  background: #fff8ee;
  color: #996800;
}

.agent-doc-body {
  min-height: 160px;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 12px 14px 16px;
}

.agent-doc-state {
  display: grid;
  gap: 8px;
  place-items: center;
  padding: 36px 8px;
  margin: 0;
  color: #6d786f;
  font-size: 13px;
  text-align: center;
}

.agent-doc-state.error {
  color: #a92d21;
}

.agent-doc-state button {
  padding: 6px 14px;
  border: 1px solid #b9d8c5;
  border-radius: 8px;
  background: #f6fbf7;
  color: #15845f;
  cursor: pointer;
}

.agent-doc-section {
  padding: 10px 11px;
  border: 1px solid transparent;
  border-radius: 10px;
}

.agent-doc-section + .agent-doc-section {
  margin-top: 6px;
}

.agent-doc-section h4 {
  margin: 0 0 6px;
  color: #10251d;
  font-size: 13px;
  font-weight: 700;
  line-height: 1.45;
  overflow-wrap: anywhere;
}

.agent-doc-text {
  margin: 0;
  color: #334238;
  font-size: 13px;
  line-height: 1.75;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.agent-doc-section.is-located {
  border-color: #b9d8c5;
  background: #f2fbf6;
}

.agent-doc-text mark {
  padding: 1px 0;
  border-radius: 3px;
  background: #ffe9a8;
  color: #1b2a21;
}

.agent-doc-foot {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px dashed #dfe8dc;
  color: #8a958e;
  font-size: 11px;
  overflow-wrap: anywhere;
}

@media (max-width: 480px) {
  .agent-doc-mask {
    align-items: flex-end;
    padding: 10px;
  }

  .agent-doc-modal {
    max-height: calc(100dvh - 76px);
    border-radius: 14px 14px 10px 10px;
  }
}
</style>
