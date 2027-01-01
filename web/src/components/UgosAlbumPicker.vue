<script setup lang="ts">
import { computed, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import InputText from 'primevue/inputtext'

const props = defineProps<{
  options: ReadonlyArray<{ label: string; value: number }>
}>()
const albumIds = defineModel<number[]>({ required: true })
const { t } = useI18n()
const search = ref('')
const query = computed(() => search.value.trim().toLocaleLowerCase())
const matches = computed(() =>
  query.value
    ? props.options.filter(({ label }) => label.toLocaleLowerCase().includes(query.value))
    : props.options,
)
const selected = computed(() => new Set(albumIds.value))
const allMatched = computed(() => matches.value.every(({ value }) => selected.value.has(value)))

function selectMatches() {
  const ids = new Set(albumIds.value)
  for (const { value } of matches.value) ids.add(value)
  albumIds.value = [...ids]
}

function clearMatches() {
  const ids = new Set(matches.value.map(({ value }) => value))
  albumIds.value = albumIds.value.filter((id) => !ids.has(id))
}
</script>

<template>
  <fieldset class="min-w-0">
    <legend class="text-[13px] font-medium text-slate-500 dark:text-slate-400">
      {{ t('cronform.field.albums') }}
    </legend>
    <div v-if="options.length" class="mt-2">
      <InputText
        v-model="search"
        type="search"
        :placeholder="t('cronform.albumPicker.search')"
        :aria-label="t('cronform.albumPicker.search')"
        class="w-full text-base!"
        @keydown.enter.prevent
        @keydown.esc.stop
      />
      <div class="flex flex-wrap items-center gap-x-3 text-[13px]">
        <span class="mr-auto text-slate-500 dark:text-slate-400" role="status">
          {{ t('cronform.albumPicker.count', { count: albumIds.length, total: options.length }) }}
        </span>
        <button
          type="button"
          :disabled="allMatched"
          class="min-h-11 cursor-pointer font-medium disabled:cursor-default disabled:opacity-40"
          @click="selectMatches"
        >
          {{
            query ? t('cronform.albumPicker.selectMatches') : t('cronform.albumPicker.selectAll')
          }}
        </button>
        <button
          type="button"
          :disabled="!matches.some(({ value }) => selected.has(value))"
          class="min-h-11 cursor-pointer font-medium disabled:cursor-default disabled:opacity-40"
          @click="clearMatches"
        >
          {{ query ? t('cronform.albumPicker.clearMatches') : t('cronform.albumPicker.clearAll') }}
        </button>
      </div>
      <div
        class="max-h-60 overflow-y-auto rounded-lg border border-slate-200 divide-y divide-slate-100 dark:border-slate-700 dark:divide-slate-800"
      >
        <label
          v-for="album in matches"
          :key="album.value"
          class="flex min-h-12 cursor-pointer items-center gap-3 px-3 py-2 text-sm"
          :class="
            selected.has(album.value)
              ? 'bg-slate-100 dark:bg-slate-800'
              : 'hover:bg-slate-50 dark:hover:bg-slate-900'
          "
        >
          <input
            v-model="albumIds"
            type="checkbox"
            :value="album.value"
            class="size-5 shrink-0 accent-slate-800 dark:accent-slate-200"
          />
          <span class="min-w-0 [overflow-wrap:anywhere]">{{ album.label }}</span>
        </label>
        <p v-if="!matches.length" class="p-3 text-sm text-slate-500 dark:text-slate-400">
          {{ t('cronform.albumPicker.noMatches') }}
        </p>
      </div>
    </div>
    <p v-else class="mt-2 text-sm text-slate-500 dark:text-slate-400">
      {{ t('cronform.albumPicker.empty') }}
    </p>
  </fieldset>
</template>
