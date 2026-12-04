import { defineStore } from 'pinia'
import { computed, ref } from 'vue'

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
  const mediaTotal = ref<number | null>(null)

  const activeCount = computed(
    () => tasks.value.filter((item) => item.status === 'running' || item.status === 'paused').length,
  )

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
    mediaTotal,
    activeCount,
    upsertTask,
    removeTask,
    clearFinished,
    setMediaTotal,
  }
})
