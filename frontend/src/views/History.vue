<template>
  <main class="history-page">
    <header>
      <div><h1>历史行程</h1><p>按最近保存时间排列 · 仅在当前浏览器中可见</p></div>
      <a-button type="primary" @click="router.push('/')">规划新旅行</a-button>
    </header>
    <a-alert v-if="error" type="warning" :message="error" show-icon>
      <template #action><a-button size="small" @click="load">重试</a-button></template>
    </a-alert>
    <a-spin v-else :spinning="busy">
      <a-empty v-if="!busy && !items.length" description="还没有行程，生成旅行计划后会自动保存在这里。" />
      <article v-for="trip in items" :key="trip.id">
        <div>
          <h2>{{ trip.city }} <small>版本 {{ trip.version }}</small></h2>
          <div>{{ trip.start_date }} 至 {{ trip.end_date }}</div>
          <p>保存于 {{ new Date(trip.updated_at).toLocaleString('zh-CN') }}</p>
        </div>
        <a-space wrap>
          <a-select v-if="trip.version > 1" v-model:value="versions[trip.id]" aria-label="查看历史版本"
                    style="width: 126px" :options="options(trip.version)" />
          <a-button @click="open(trip)">{{ versions[trip.id] === trip.version ? '查看行程' : '预览旧版' }}</a-button>
          <a-popconfirm title="删除这份行程及其所有历史版本？此操作无法撤销。" ok-text="删除" cancel-text="取消" @confirm="remove(trip)">
            <a-button danger type="text">删除</a-button>
          </a-popconfirm>
        </a-space>
      </article>
      <a-pagination v-if="total > size" :current="page" :total="total" :page-size="size" :show-size-changer="false"
                    @change="change" />
    </a-spin>
    <p class="footnote">清除浏览器 Cookie 后将无法再访问这些行程。清除偏好不会删除历史行程。</p>
  </main>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { message } from 'ant-design-vue'
import api from '@/services/api'

interface TripSummary {
  id: string
  city: string
  version: number
  start_date: string
  end_date: string
  updated_at: string
}
const router = useRouter()
const items = ref<TripSummary[]>([])
const versions = ref<Record<string, number>>({})
const total = ref(0)
const page = ref(1)
const size = 8
const busy = ref(true)
const error = ref('')
const options = (n: number) => Array.from({ length: n }, (_, i) => ({
  value: n - i, label: i === 0 ? `最新版本 ${n}` : `版本 ${n - i}`
}))

async function load() {
  busy.value = true
  error.value = ''
  try {
    const { data } = await api.get('/api/trip/history', { params: { page: page.value, size } })
    items.value = data.data.items
    total.value = data.data.total
    versions.value = Object.fromEntries(items.value.map(t => [t.id, t.version]))
  } catch (e: any) {
    error.value = e.response?.data?.detail || '读取历史行程失败'
  } finally { busy.value = false }
}
function change(next: number) {
  page.value = next
  void load()
}
function open(t: TripSummary) {
  const version = versions.value[t.id]
  router.push({ path: '/result', query: { id: t.id, version: version === t.version ? undefined : version } })
}
async function remove(t: TripSummary) {
  try {
    await api.delete('/api/trip/history/' + t.id, { params: { version: t.version } })
    message.success('已删除行程和全部版本')
    if (items.value.length === 1 && page.value > 1) page.value--
  } catch (e: any) { message.error(e.response?.data?.detail || '删除失败') }
  await load()
}
onMounted(load)
</script>

<style scoped>
.history-page { max-width: 940px; margin: 0 auto; padding: 44px 20px; min-height: 74vh; }
header, article { display: flex; align-items: center; justify-content: space-between; gap: 16px; flex-wrap: wrap; }
header { margin-bottom: 28px; }
h1, h2 { color: var(--app-brand-deep); margin: 0 0 6px; }
small { color: #376763; font-size: 13px; margin-left: 10px; font-weight: 500; }
p { color: #596d79; margin: 6px 0 0; font-size: 14px; }
article { background: white; padding: 20px 24px; border-radius: 14px; border: 1px solid #dce5e3; margin-bottom: 14px; }
.footnote { margin-top: 28px; }
</style>
