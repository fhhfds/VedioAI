import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { fetchStudyTaskSummary, type StudyTaskItem } from '@/api/study4b'

export type StudioTaskStatus = 'running' | 'paused' | 'done' | 'error'

export interface StudioTask {
  id: string
  name: string
  stage: string
  progress: number | null
  status: StudioTaskStatus
  updatedAt: number
}

export const useTasksStore = defineStore('tasks', () => {
  const tasks = ref<StudioTask[]>([])
  const remoteTasks = ref<StudyTaskItem[]>([])
  const mediaTotal = ref<number | null>(null)

  const activeCount = computed(() =>
    tasks.value.filter((item) => item.status === 'running' || item.status === 'paused').length
    + remoteTasks.value.filter((item) => item.status.endsWith('QUEUED') || item.status.endsWith('RUNNING') || item.status === 'DRAFT' || item.status === 'UNKNOWN').length,
  )

  async function refreshRemoteTasks() {
    try {
      const res = await fetchStudyTaskSummary()
      remoteTasks.value = res.items
    } catch {
      // Keep previous list if transient refresh fails.
    }
  }

  function upsertTask(task: Omit<StudioTask, 'updatedAt'>) {
    const next: StudioTask = { ...task, updatedAt: Date.now() }
    const index = tasks.value.findIndex((item) => item.id === task.id)
    if (index >= 0) {
      tasks.value[index] = next
    } else {
      tasks.value.unshift(next)
      if (tasks.value.length > 12) tasks.value.pop()
    }
  }

  function removeTask(id: string) {
    tasks.value = tasks.value.filter((item) => item.id !== id)
  }

  function clearFinished() {
    tasks.value = tasks.value.filter((item) => item.status === 'running' || item.status === 'paused')
  }

  function setMediaTotal(total: number) {
    mediaTotal.value = total
  }

  return {
    tasks,
    remoteTasks,
    mediaTotal,
    activeCount,
    upsertTask,
    removeTask,
    clearFinished,
    refreshRemoteTasks,
    setMediaTotal,
  }
})
