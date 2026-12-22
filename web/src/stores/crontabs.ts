import { defineStore } from 'pinia'
import { api } from '@/ApiInstance'
import { useAsyncList } from '@/stores/createAsyncList'
import type { CrontabDto } from '@/__generated/model/dto'
import type { CrontabCreateInput, CrontabUpdateInput } from '@/__generated/model/static'

type Crontab = CrontabDto['CrontabController/DEFAULT_CRONTAB']

export const useCrontabsStore = defineStore('crontabs', () => {
  const {
    items: crontabs,
    loading,
    loaded,
    error,
    fetch: fetchCrontabs,
    refresh: refreshCrontabs,
    reset,
  } = useAsyncList<Crontab>(() => api.crontabController.listCrontabs())

  async function createCrontab(body: CrontabCreateInput) {
    const created = await api.crontabController.createCrontab({ body })
    await refreshCrontabs()
    return created
  }

  async function updateCrontab(crontabId: number, body: CrontabUpdateInput) {
    const updated = await api.crontabController.updateCrontab({ crontabId, body })
    crontabs.value = crontabs.value.map((c) => (c.id === crontabId ? updated : c))
    return updated
  }

  async function deleteCrontab(crontabId: number) {
    await api.crontabController.deleteCrontab({ crontabId })
    crontabs.value = crontabs.value.filter((c) => c.id !== crontabId)
  }

  return {
    crontabs,
    loading,
    loaded,
    error,
    fetchCrontabs,
    refreshCrontabs,
    createCrontab,
    updateCrontab,
    deleteCrontab,
    reset,
  }
})
