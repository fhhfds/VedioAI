<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'

import { AuthApiError } from '@/api/auth'
import { fetchMediaList, fetchPlaybackTicket, type MediaSummary } from '@/api/media'

interface ScriptSegment {
  id: string
  startSec: number
  endSec: number
  text: string
}

const voicePresets = [
  { id: 'doc', name: '沉稳纪录', desc: '低沉克制' },
  { id: 'tech', name: '干练测评', desc: '节奏明快' },
  { id: 'film', name: '电影叙事', desc: '情绪丰沛' },
] as const

const route = useRoute()

const mediaList = ref<MediaSummary[]>([])
const loadingList = ref(false)
const listError = ref('')
const selectedMediaId = ref('')

const playbackUrl = ref('')
const playbackLoading = ref(false)
const playbackError = ref('')
const videoRef = ref<HTMLVideoElement | null>(null)

const voice = ref<(typeof voicePresets)[number]['id']>('doc')
const speed = ref(1.05)
const duckingDb = ref(-14)
const segments = ref<ScriptSegment[]>([])
const activeSegmentId = ref('')
const notice = ref('')

const activeSegment = computed(() =>
  segments.value.find((item) => item.id === activeSegmentId.value) ?? null,
)
const totalChars = computed(() =>
  segments.value.reduce((sum, item) => sum + item.text.trim().length, 0),
)

let ticketSequence = 0

async function loadMedia() {
  loadingList.value = true
  listError.value = ''
  try {
    const page = await fetchMediaList({
      status: 'READY',
      page: 1,
      pageSize: 50,
      sort: 'CREATED_DESC',
    })
    mediaList.value = page.items
    const queryId = typeof route.query.mediaId === 'string' ? route.query.mediaId : ''
    if (queryId && page.items.some((item) => item.mediaId === queryId)) {
      selectedMediaId.value = queryId
    } else if (page.items[0]) {
      selectedMediaId.value = page.items[0].mediaId
    }
  } catch (error) {
    listError.value = error instanceof AuthApiError ? error.message : '无法加载可用素材。'
  } finally {
    loadingList.value = false
  }
}

async function loadTicket(mediaId: string) {
  const seq = ++ticketSequence
  playbackUrl.value = ''
  playbackError.value = ''
  notice.value = ''
  segments.value = []
  activeSegmentId.value = ''
  if (!mediaId) return

  playbackLoading.value = true
  try {
    const ticket = await fetchPlaybackTicket(mediaId)
    if (seq !== ticketSequence) return
    playbackUrl.value = ticket.url
  } catch (error) {
    if (seq !== ticketSequence) return
    playbackError.value = error instanceof AuthApiError ? error.message : '无法获取播放地址。'
  } finally {
    if (seq === ticketSequence) playbackLoading.value = false
  }
}

watch(selectedMediaId, (id) => {
  void loadTicket(id)
})

function addSegment() {
  const current = videoRef.value ? Math.floor(videoRef.value.currentTime) : 0
  const startSec = segments.value.length > 0 && current === 0
    ? segments.value[segments.value.length - 1]!.endSec
    : current
  const seg: ScriptSegment = {
    id: `seg-${Date.now()}-${Math.random().toString(36).slice(2, 5)}`,
    startSec,
    endSec: startSec + 15,
    text: '',
  }
  segments.value = [...segments.value, seg]
  activeSegmentId.value = seg.id
}

function focusSegment(seg: ScriptSegment) {
  activeSegmentId.value = seg.id
  if (videoRef.value) {
    videoRef.value.currentTime = seg.startSec
  }
}

function removeSegment(id: string) {
  segments.value = segments.value.filter((item) => item.id !== id)
  if (activeSegmentId.value === id) {
    activeSegmentId.value = segments.value[0]?.id ?? ''
  }
}

function requestSynthesize() {
  notice.value = 'AI 解说合成与导出接口待后端接入，当前脚本保留在本页会话中。'
}

function formatClock(seconds: number) {
  const s = Math.max(0, Math.floor(seconds))
  const m = Math.floor(s / 60)
  const r = s % 60
  return `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`
}

onMounted(loadMedia)
</script>

<template>
  <section class="page">
    <header class="page-header">
      <h1>AI 解说</h1>
      <div v-if="mediaList.length > 0" class="nar-header-actions">
        <select v-model="selectedMediaId" class="studio-select" aria-label="选择视频素材">
          <option v-for="item in mediaList" :key="item.mediaId" :value="item.mediaId">
            {{ item.displayName }}
          </option>
        </select>
        <button class="btn-ghost" type="button" @click="addSegment">添加分段</button>
        <button class="primary" type="button" :disabled="segments.length === 0" @click="requestSynthesize">
          生成解说成片
        </button>
      </div>
    </header>

    <p v-if="notice" class="auth-message" role="status">{{ notice }}</p>

    <section v-if="listError" class="empty-box error" role="alert">
      <h2>加载失败</h2>
      <p>{{ listError }}</p>
      <button class="primary" type="button" @click="loadMedia">重试</button>
    </section>

    <section v-else-if="loadingList" class="empty-box">
      <p>正在加载素材…</p>
    </section>

    <section v-else-if="mediaList.length === 0" class="empty-box">
      <h2>暂无可配音的就绪素材</h2>
      <RouterLink class="primary" :to="{ name: 'media' }">前往素材库上传</RouterLink>
    </section>

    <div v-else class="nar-grid">
      <div class="card nar-preview-card">
        <div class="nar-viewport">
          <video
            v-if="playbackUrl"
            ref="videoRef"
            class="nar-video"
            :src="playbackUrl"
            controls
            playsinline
            @error="playbackError = '视频加载失败'"
          ></video>
          <div v-else class="nar-placeholder">
            <span>{{ playbackLoading ? '正在加载视频…' : playbackError || '选择素材开始编辑' }}</span>
          </div>

          <div v-if="activeSegment?.text.trim()" class="subtitle-overlay">
            <span>{{ activeSegment.text }}</span>
          </div>
        </div>

        <div class="nar-controls">
          <div>
            <span class="control-label">解说音色</span>
            <div class="voice-grid">
              <button
                v-for="preset in voicePresets"
                :key="preset.id"
                type="button"
                :class="['voice-card', { active: voice === preset.id }]"
                @click="voice = preset.id"
              >
                <strong>{{ preset.name }}</strong>
                <span>{{ preset.desc }}</span>
              </button>
            </div>
          </div>

          <div class="sliders-row">
            <label class="slider-field">
              <span class="slider-head">
                <span>口播语速</span>
                <span class="mono slider-val">{{ speed.toFixed(2) }}x</span>
              </span>
              <input v-model.number="speed" type="range" min="0.8" max="1.4" step="0.05">
            </label>

            <label class="slider-field">
              <span class="slider-head">
                <span>背景压低</span>
                <span class="mono">{{ duckingDb }} dB</span>
              </span>
              <input v-model.number="duckingDb" type="range" min="-24" max="-4" step="2">
            </label>
          </div>
        </div>
      </div>

      <section class="card script-card">
        <div class="script-head">
          <h2>时间码分镜脚本</h2>
          <span class="mono script-meta">{{ segments.length }} 段落 · {{ totalChars }} 字</span>
        </div>

        <div v-if="segments.length === 0" class="script-empty">
          <p>暂无解说分段</p>
          <button class="btn-ghost" type="button" @click="addSegment">添加分段</button>
        </div>

        <div v-else class="script-list">
          <div
            v-for="seg in segments"
            :key="seg.id"
            :class="['script-item', { active: activeSegmentId === seg.id }]"
            @click="focusSegment(seg)"
          >
            <div class="script-item-head">
              <span class="mono script-time">{{ formatClock(seg.startSec) }} – {{ formatClock(seg.endSec) }}</span>
              <button class="script-remove" type="button" aria-label="删除段落" @click.stop="removeSegment(seg.id)">×</button>
            </div>
            <textarea
              v-model="seg.text"
              rows="2"
              placeholder="输入该时间段的解说文案…"
              @focus="activeSegmentId = seg.id"
            ></textarea>
          </div>
        </div>
      </section>
    </div>
  </section>
</template>

<style scoped>
.nar-header-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.studio-select {
  height: 36px;
  max-width: 260px;
  padding: 0 11px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--panel);
  color: var(--text);
  font-size: 13px;
}

.empty-box {
  display: grid;
  justify-items: center;
  gap: 12px;
  padding: 56px 20px;
  border: 1px dashed var(--line-strong);
  border-radius: 14px;
  text-align: center;
}

.empty-box.error {
  border-color: var(--error-line);
  background: var(--error-soft);
}

.empty-box h2 {
  margin: 0;
  font-size: 15px;
}

.empty-box p {
  margin: 0;
  color: var(--text-secondary);
  font-size: 13px;
}

.nar-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.35fr);
  gap: 18px;
  align-items: start;
}

.nar-preview-card {
  padding: 0;
  overflow: hidden;
}

.nar-viewport {
  position: relative;
  aspect-ratio: 16 / 9;
  background: #000;
}

.nar-video {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
}

.nar-placeholder {
  display: grid;
  width: 100%;
  height: 100%;
  place-items: center;
  color: var(--muted);
  font-size: 13px;
}

.subtitle-overlay {
  position: absolute;
  inset: auto 14px 44px;
  text-align: center;
  pointer-events: none;
}

.subtitle-overlay span {
  display: inline-block;
  padding: 5px 12px;
  border-radius: 7px;
  background: rgb(10 10 14 / 80%);
  color: #fff;
  font-size: 13px;
  backdrop-filter: blur(8px);
}

.nar-controls {
  display: grid;
  gap: 16px;
  padding: 16px;
}

.control-label {
  display: block;
  margin-bottom: 8px;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 560;
}

.voice-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}

.voice-card {
  display: grid;
  gap: 3px;
  padding: 10px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
  color: var(--text);
  text-align: left;
  cursor: pointer;
  transition: border-color 140ms ease, background-color 140ms ease;
}

.voice-card strong {
  font-size: 12.5px;
  font-weight: 600;
}

.voice-card span {
  color: var(--muted);
  font-size: 11px;
}

.voice-card.active {
  border-color: var(--amber-line);
  background: var(--amber-soft);
}

.voice-card.active strong {
  color: var(--amber);
}

.sliders-row {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--line);
}

.slider-field {
  display: grid;
  gap: 6px;
  font-size: 12px;
  color: var(--text-secondary);
}

.slider-head {
  display: flex;
  justify-content: space-between;
}

.slider-val {
  color: var(--amber);
}

.slider-field input[type='range'] {
  width: 100%;
  accent-color: var(--amber);
  cursor: pointer;
}

.script-card {
  display: grid;
  gap: 14px;
  padding: 16px;
}

.script-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--line);
}

.script-head h2 {
  margin: 0;
  font-size: 14px;
}

.script-meta {
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--inset);
  color: var(--text-secondary);
  font-size: 12px;
}

.script-empty {
  display: grid;
  justify-items: center;
  gap: 10px;
  padding: 40px 12px;
  text-align: center;
}

.script-empty p {
  margin: 0;
  color: var(--muted);
  font-size: 13px;
}

.script-list {
  display: grid;
  gap: 10px;
}

.script-item {
  display: grid;
  gap: 8px;
  padding: 12px;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--inset);
  cursor: pointer;
  transition: border-color 150ms ease, background-color 150ms ease;
}

.script-item.active {
  border-color: var(--amber-line);
  background: var(--elevated);
}

.script-item-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.script-time {
  padding: 2px 7px;
  border-radius: 5px;
  background: var(--panel);
  color: var(--amber);
  font-size: 11px;
}

.script-remove {
  border: 0;
  background: transparent;
  color: var(--muted);
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
}

.script-remove:hover {
  color: var(--error);
}

.script-item textarea {
  width: 100%;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--text);
  font-size: 13.5px;
  line-height: 1.6;
  resize: vertical;
  outline: none;
}

.script-item textarea::placeholder {
  color: var(--muted);
}

@media (max-width: 960px) {
  .nar-grid {
    grid-template-columns: 1fr;
  }
}
</style>