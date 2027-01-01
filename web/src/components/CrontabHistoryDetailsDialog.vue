<script setup lang="ts">
import { computed, onUnmounted, ref, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { storeToRefs } from 'pinia'
import Button from 'primevue/button'
import Column from 'primevue/column'
import DataTable from 'primevue/datatable'
import Dialog from 'primevue/dialog'
import Paginator from 'primevue/paginator'
import Tag from 'primevue/tag'
import type { CrontabHistoryDetailDto } from '@/__generated/model/dto'
import type { CrontabHistoryGroup } from '@/__generated/model/static'
import { api } from '@/ApiInstance'
import { formatErrorMessage } from '@/utils/error'
import { usePlatformStore } from '@/stores/platform'
import { extractParentDirectory, openFnosFileManager } from '@/utils/fnosBridge'
import { resolveHistoryRunStatus } from '@/utils/historyStatus'

type CrontabHistoryDetail =
  CrontabHistoryDetailDto['CrontabController/CRONTAB_HISTORY_DETAIL_FETCHER']

const props = defineProps<{
  history: CrontabHistoryGroup
  historyError: boolean
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'refresh'): void
}>()

const { t, locale } = useI18n()
const history = shallowRef(props.history)
const rows = shallowRef<ReadonlyArray<CrontabHistoryDetail>>([])
const pageIndex = ref(0)
const pageSize = ref(10)
const totalRowCount = ref(props.history.detailsCount)
const loading = ref(false)
const detailError = ref<string | null>(null)
const error = computed(
  () => detailError.value || (props.historyError ? t('schedule.row.historyLoadFailed') : null),
)
let requestSeq = 0

async function loadHistoryDetails() {
  const seq = ++requestSeq
  const snapshot = props.history
  loading.value = true
  try {
    const page = await api.crontabController.listCrontabHistoryDetails({
      id: snapshot.historyId,
      pageIndex: pageIndex.value,
      pageSize: pageSize.value,
    })
    if (seq !== requestSeq) return
    const lastPage = Math.max(0, Math.ceil(page.totalRowCount / pageSize.value) - 1)
    if (pageIndex.value > lastPage) {
      pageIndex.value = lastPage
      return
    }
    // 同时提交本次执行的头部和当前页，避免把收尾前的明细当成最终结果。
    history.value = snapshot
    rows.value = page.rows
    totalRowCount.value = page.totalRowCount
    detailError.value = null
  } catch (err) {
    if (seq !== requestSeq) return
    history.value = snapshot
    rows.value = []
    totalRowCount.value = snapshot.detailsCount
    detailError.value = formatErrorMessage(err, t('schedule.details.loadError'))
  } finally {
    if (seq === requestSeq) loading.value = false
  }
}

watch(
  [() => props.history, pageIndex, pageSize],
  ([next, index, size], [prev, oldIndex, oldSize]) => {
    if (index !== oldIndex || size !== oldSize) {
      rows.value = []
      detailError.value = null
    } else if (loading.value && next.endTime === prev?.endTime && next.running === prev?.running) {
      return
    } else if (
      prev?.endTime &&
      next.endTime === prev.endTime &&
      next.detailsCount === prev.detailsCount &&
      next.failedDetailsCount === prev.failedDetailsCount
    ) {
      return
    }
    void loadHistoryDetails()
  },
  { immediate: true },
)

onUnmounted(() => {
  requestSeq++
})

function refresh() {
  if (props.history.endTime) void loadHistoryDetails()
  if (!props.history.endTime || props.historyError) emit('refresh')
}

const maximized = ref(false)

const first = computed(() => pageIndex.value * pageSize.value)
const dialogStyle = computed(() =>
  maximized.value
    ? {
        width: '100vw',
        height: '100vh',
        maxHeight: '100vh',
      }
    : undefined,
)
const dialogPt = computed(() => ({
  root: {
    class: maximized.value ? '!m-0 flex h-screen max-h-screen flex-col' : 'flex flex-col',
  },
  content: {
    class: 'flex min-h-0 flex-1 flex-col overflow-hidden',
  },
}))

const { isFnos } = storeToRefs(usePlatformStore())

function openParentInFileManager(filePath: string) {
  const parentDir = extractParentDirectory(filePath)
  void openFnosFileManager(parentDir)
}

const historyStatus = computed(() => resolveHistoryRunStatus(history.value))

function formatTime(value?: string) {
  if (!value) return '-'
  try {
    const date = new Date(value)
    if (Number.isNaN(date.getTime())) return value
    return date.toLocaleString(locale.value)
  } catch {
    return value
  }
}

function resolveAssetId(detail: CrontabHistoryDetail) {
  return detail.asset?.id ?? '-'
}

function resolveAlbumName(detail: CrontabHistoryDetail) {
  return detail.asset?.album?.name?.trim() || '-'
}

function resolveAlbumId(detail: CrontabHistoryDetail) {
  return detail.asset?.album?.id ?? '-'
}

function resolveMessage(detail: CrontabHistoryDetail) {
  const reason = detail.message?.trim()
  if (!history.value.endTime || !history.value.failedDetailsCount) return reason
  let issue: string | undefined
  if (!detail.downloadCompleted) issue = t('schedule.details.downloadFailed')
  else if (!detail.sha1Verified || !detail.exifFilled || !detail.fsTimeUpdated) {
    issue = t('schedule.details.processingFailed')
  }
  return [issue, reason].filter(Boolean).join(' · ')
}

function resolveStepStatus(value?: boolean) {
  return value
    ? { severity: 'success' as const, label: t('schedule.status.completed') }
    : { severity: 'warn' as const, label: t('schedule.status.incomplete') }
}

const stepColumns = computed(() => [
  { key: 'downloadCompleted' as const, label: t('schedule.details.colDownload'), width: '6rem' },
  { key: 'sha1Verified' as const, label: 'SHA1', width: '6rem' },
  { key: 'exifFilled' as const, label: 'EXIF', width: '6rem' },
  { key: 'fsTimeUpdated' as const, label: t('schedule.details.colFsTime'), width: '7rem' },
])

function resolveStepBadges(item: CrontabHistoryDetail) {
  return stepColumns.value.map((col) => ({
    key: col.key,
    colLabel: col.label,
    ...resolveStepStatus(item[col.key]),
  }))
}

function handlePage(event: { page?: number; rows?: number }) {
  pageIndex.value = event.page ?? 0
  pageSize.value = event.rows ?? pageSize.value
}

const stepTagClass = '!whitespace-nowrap !text-[13px]'
</script>

<template>
  <Dialog
    :visible="true"
    @update:visible="!$event && emit('close')"
    modal
    maximizable
    :class="maximized ? '' : 'w-full sm:w-[95vw] sm:max-w-6xl'"
    :style="dialogStyle"
    :pt="dialogPt"
    :header="t('schedule.details.title')"
    @maximize="maximized = true"
    @unmaximize="maximized = false"
  >
    <div class="flex min-h-0 flex-1 flex-col gap-4 pt-2">
      <div
        class="flex flex-col gap-3 rounded-lg bg-slate-50 dark:bg-slate-900/40 ring-1 ring-slate-200/70 dark:ring-slate-700/70 p-4"
      >
        <div class="flex flex-col gap-3 sm:flex-row sm:items-start sm:justify-between">
          <div class="space-y-2 min-w-0">
            <div class="flex items-center gap-2 flex-wrap">
              <span class="text-sm font-medium text-slate-700 dark:text-slate-200">
                {{ formatTime(history.startTime) }} → {{ formatTime(history.endTime) }}
              </span>
              <Tag :severity="historyStatus.severity" :value="t(historyStatus.labelKey)" />
            </div>
            <div
              class="text-[13px] text-slate-500 dark:text-slate-400 flex flex-wrap gap-x-4 gap-y-1"
            >
              <span>{{ t('schedule.details.historyId', { id: history.historyId }) }}</span>
              <span>{{ t('schedule.details.totalCount', { n: totalRowCount }) }}</span>
              <span>{{ t('schedule.details.pageSize', { n: pageSize }) }}</span>
            </div>
          </div>

          <Button
            :label="t('schedule.details.manualRefresh')"
            icon="pi pi-refresh"
            size="small"
            severity="secondary"
            :loading="loading"
            @click="refresh"
          />
        </div>

        <div
          v-if="error"
          class="rounded-md bg-red-50 dark:bg-red-950/40 text-red-700 dark:text-red-300 text-sm px-3 py-2 ring-1 ring-red-200 dark:ring-red-900/60"
        >
          {{ error }}
        </div>
      </div>

      <div class="min-h-0 flex-1 overflow-y-auto md:overflow-hidden">
        <!-- Mobile card list -->
        <div class="flex flex-col gap-3 md:hidden">
          <div
            v-if="loading && rows.length === 0"
            class="py-8 text-center text-sm text-slate-500 dark:text-slate-400"
          >
            <i class="pi pi-spin pi-spinner mr-2" />
            {{ t('common.status.loading') }}
          </div>
          <div
            v-else-if="rows.length === 0"
            class="py-6 text-center text-sm text-slate-500 dark:text-slate-400"
          >
            {{ error ? t('schedule.details.loadFailedRetry') : t('schedule.details.empty') }}
          </div>
          <div
            v-for="item in rows"
            :key="item.id"
            class="rounded-lg border border-slate-200/80 bg-white/80 p-3 space-y-2 dark:border-slate-700/70 dark:bg-slate-900/50"
          >
            <div class="flex items-start justify-between gap-2">
              <div class="min-w-0 flex-1">
                <div class="text-sm font-medium text-slate-800 dark:text-slate-100 truncate">
                  {{ resolveAlbumName(item) }}
                </div>
                <div class="font-mono text-xs text-slate-500 dark:text-slate-400">
                  {{ resolveAssetId(item) }} · {{ formatTime(item.downloadTime) }}
                </div>
              </div>
              <Button
                v-if="isFnos && item.filePath"
                icon="pi pi-folder-open"
                severity="secondary"
                text
                rounded
                size="small"
                class="shrink-0 !h-7 !w-7"
                :aria-label="t('schedule.details.openInFileManager')"
                @click="openParentInFileManager(item.filePath)"
              />
            </div>

            <div
              v-if="item.filePath"
              class="rounded bg-slate-50 px-2 py-1.5 font-mono text-xs text-slate-600 break-all dark:bg-slate-800/60 dark:text-slate-300"
            >
              {{ item.filePath }}
            </div>

            <div class="flex flex-wrap items-center gap-1.5">
              <Tag
                v-for="badge in resolveStepBadges(item)"
                :key="badge.key"
                class="!text-xs"
                :severity="badge.severity"
                :value="`${badge.colLabel}: ${badge.label}`"
              />
            </div>

            <div
              v-if="resolveMessage(item)"
              class="text-xs text-slate-600 dark:text-slate-300 break-all whitespace-pre-wrap"
            >
              {{ resolveMessage(item) }}
            </div>
          </div>

          <Paginator
            v-if="totalRowCount > pageSize"
            :rows="pageSize"
            :first="first"
            :total-records="totalRowCount"
            template="PrevPageLink PageLinks NextPageLink"
            @page="handlePage"
          />
        </div>

        <!-- Desktop DataTable -->
        <DataTable
          :value="rows"
          :loading="loading && !rows.length"
          :rows="pageSize"
          :first="first"
          :total-records="totalRowCount"
          paginator
          lazy
          scrollable
          scroll-height="flex"
          removable-sort
          size="small"
          class="hidden h-full text-sm md:block"
          @page="handlePage"
        >
          <template #empty>
            <div class="text-center text-slate-500 dark:text-slate-400 py-6">
              {{ error ? t('schedule.details.loadFailedRetry') : t('schedule.details.empty') }}
            </div>
          </template>

          <Column :header="t('schedule.details.colAsset')" style="min-width: 12rem">
            <template #body="{ data }">
              <span class="font-mono text-sm text-slate-700 dark:text-slate-200">
                {{ resolveAssetId(data) }}
              </span>
            </template>
          </Column>

          <Column :header="t('schedule.details.colAlbum')" style="min-width: 10rem">
            <template #body="{ data }">
              <div class="flex flex-col gap-1">
                <span class="text-slate-700 dark:text-slate-200">
                  {{ resolveAlbumName(data) }}
                </span>
                <span class="font-mono text-[13px] text-slate-500 dark:text-slate-400">
                  {{ 'ID ' + resolveAlbumId(data) }}
                </span>
              </div>
            </template>
          </Column>

          <Column :header="t('schedule.details.colFilePath')" style="min-width: 18rem">
            <template #body="{ data }">
              <div class="flex items-center gap-1.5">
                <span class="font-mono text-[13px] text-slate-600 dark:text-slate-300 break-all">
                  {{ data.filePath || '-' }}
                </span>
                <Button
                  v-if="isFnos && data.filePath"
                  icon="pi pi-folder-open"
                  severity="secondary"
                  text
                  rounded
                  size="small"
                  class="shrink-0 !h-7 !w-7"
                  :aria-label="t('schedule.details.openInFileManager')"
                  v-tooltip.top="t('schedule.details.openInFileManager')"
                  @click="openParentInFileManager(data.filePath)"
                />
              </div>
            </template>
          </Column>

          <Column :header="t('schedule.details.colDownloadTime')" style="min-width: 11rem">
            <template #body="{ data }">
              <span class="text-slate-600 dark:text-slate-300">
                {{ formatTime(data.downloadTime) }}
              </span>
            </template>
          </Column>

          <Column
            v-for="col in stepColumns"
            :key="col.key"
            :header="col.label"
            :style="{ width: col.width }"
          >
            <template #body="{ data }">
              <Tag
                :class="stepTagClass"
                :severity="resolveStepStatus(data[col.key]).severity"
                :value="resolveStepStatus(data[col.key]).label"
              />
            </template>
          </Column>

          <Column :header="t('schedule.details.colMessage')" style="min-width: 16rem">
            <template #body="{ data }">
              <div class="text-sm text-slate-700 dark:text-slate-200 break-all whitespace-pre-wrap">
                {{ resolveMessage(data) || '—' }}
              </div>
            </template>
          </Column>
        </DataTable>
      </div>
    </div>
  </Dialog>
</template>
