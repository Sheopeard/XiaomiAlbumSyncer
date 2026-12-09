<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import Button from 'primevue/button'
import InputText from 'primevue/inputtext'
import Select from 'primevue/select'
import Tag from 'primevue/tag'
import { useToast } from 'primevue/usetoast'
import { api } from '@/ApiInstance'
import type { ApplicationLogPage } from '@/__generated/model/static'

const { t, locale } = useI18n()
const toast = useToast()
const search = ref('')
const level = ref('')
const source = ref('')
const autoRefresh = ref(true)
const loading = ref(true)
const error = ref(false)
const logs = ref<ApplicationLogPage>()
let request = 0
let interval: number | undefined

const levels = computed(() => [
  { label: t('logs.allLevels'), value: '' },
  ...['INFO', 'WARN', 'ERROR'].map((value) => ({ label: value, value })),
])
const sources = computed(() => {
  const values = new Set(logs.value?.sources)
  if (source.value) values.add(source.value)
  return [
    { label: t('logs.allSources'), value: '' },
    ...Array.from(values, (value) => ({ label: value, value })),
  ]
})
const filtered = computed(() => Boolean(search.value.trim() || level.value || source.value))
const timestamp = computed(
  () =>
    new Intl.DateTimeFormat(locale.value, {
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hour12: false,
    }),
)
const severity = { INFO: 'info', WARN: 'warn', ERROR: 'danger' } as const

async function refresh() {
  const current = ++request
  loading.value = true
  try {
    const page = await api.logController.list({
      level: level.value || undefined,
      source: source.value || undefined,
      q: search.value.trim() || undefined,
      limit: 200,
    })
    if (current !== request) return
    logs.value = page
    error.value = false
  } catch {
    if (current === request) error.value = true
  } finally {
    if (current === request) loading.value = false
  }
}

watch([search, level, source], (_, __, onCleanup) => {
  request++
  loading.value = true
  const timer = window.setTimeout(refresh, 220)
  onCleanup(() => window.clearTimeout(timer))
})

function scheduleRefresh() {
  window.clearInterval(interval)
  if (autoRefresh.value) {
    interval = window.setInterval(() => {
      if (!loading.value && !document.hidden) void refresh()
    }, 5000)
  }
}

watch(autoRefresh, (enabled) => {
  scheduleRefresh()
  if (enabled && !loading.value) void refresh()
})

onMounted(() => {
  void refresh()
  scheduleRefresh()
})
onUnmounted(() => {
  request++
  window.clearInterval(interval)
})

async function copyResults() {
  if (!logs.value?.entries.length) return
  const content = logs.value.entries
    .map((entry) =>
      [
        [timestamp.value.format(entry.timestamp), entry.level, entry.source, entry.message].join(
          '  ',
        ),
        entry.stackTrace,
      ]
        .filter(Boolean)
        .join('\n'),
    )
    .join('\n')

  try {
    if (navigator.clipboard) {
      await navigator.clipboard.writeText(content)
    } else {
      const active = document.activeElement
      const input = document.createElement('textarea')
      input.value = content
      input.readOnly = true
      input.className = 'fixed top-0 left-0 h-px w-px opacity-0'
      document.body.append(input)
      try {
        input.select()
        if (!document.execCommand('copy')) throw new Error()
      } finally {
        input.remove()
        if (active instanceof HTMLElement) active.focus()
      }
    }
    toast.add({ severity: 'success', summary: t('logs.copied'), life: 2500 })
  } catch {
    toast.add({ severity: 'error', summary: t('logs.copyFailed'), life: 3000 })
  }
}
</script>

<template>
  <div class="mx-auto flex min-h-0 w-full max-w-6xl flex-1 flex-col px-4 pt-6 pb-4 sm:px-6">
    <div class="flex shrink-0 flex-wrap items-center justify-between gap-3">
      <h1 class="text-xl font-semibold tracking-tight text-slate-800 dark:text-slate-100">
        {{ t('logs.title') }}
      </h1>
      <div class="flex items-center gap-1">
        <Button
          :icon="autoRefresh ? 'pi pi-pause' : 'pi pi-play'"
          :aria-label="t(autoRefresh ? 'logs.pause' : 'logs.resume')"
          v-tooltip.bottom="t(autoRefresh ? 'logs.pause' : 'logs.resume')"
          severity="secondary"
          text
          rounded
          @click="autoRefresh = !autoRefresh"
        />
        <Button
          icon="pi pi-refresh"
          :aria-label="t('logs.refresh')"
          v-tooltip.bottom="t('logs.refresh')"
          severity="secondary"
          text
          rounded
          :loading="loading"
          @click="refresh"
        />
        <Button
          icon="pi pi-copy"
          :aria-label="t('logs.copy')"
          v-tooltip.bottom="t('logs.copy')"
          severity="secondary"
          text
          rounded
          :disabled="loading || !logs?.entries.length"
          @click="copyResults"
        />
      </div>
    </div>

    <div
      class="mt-4 flex min-h-48 flex-1 flex-col overflow-hidden rounded-lg border border-slate-200/80 bg-white/70 backdrop-blur-sm dark:border-slate-800/80 dark:bg-slate-900/60"
    >
      <div class="grid shrink-0 grid-cols-2 gap-2.5 p-4 sm:grid-cols-[minmax(0,1fr)_9rem_12rem]">
        <div class="relative col-span-2 min-w-0 sm:col-span-1">
          <label for="log-search" class="sr-only">{{ t('logs.search') }}</label>
          <i
            class="pi pi-search pointer-events-none absolute top-1/2 left-3 z-1 -translate-y-1/2 text-sm text-slate-400"
            aria-hidden="true"
          />
          <InputText
            id="log-search"
            v-model="search"
            :placeholder="t('logs.search')"
            :maxlength="200"
            class="w-full pl-9!"
          />
        </div>
        <div class="min-w-0">
          <Select
            v-model="level"
            :options="levels"
            option-label="label"
            option-value="value"
            :aria-label="t('logs.level')"
            :placeholder="t('logs.allLevels')"
            class="w-full"
          />
        </div>
        <div class="min-w-0">
          <Select
            v-model="source"
            :options="sources"
            option-label="label"
            option-value="value"
            :aria-label="t('logs.source')"
            :placeholder="t('logs.allSources')"
            class="w-full"
          />
        </div>
      </div>

      <div
        class="flex shrink-0 flex-wrap items-center justify-between gap-x-3 gap-y-1 border-y border-slate-200/70 px-4 py-2 text-xs text-slate-500 dark:border-slate-800/80 dark:text-slate-400"
      >
        <span v-if="logs">{{
          t(logs.hasMore ? 'logs.moreResults' : 'logs.resultCount', { count: logs.entries.length })
        }}</span>
        <span class="ml-auto inline-flex items-center gap-1.5">
          <span
            :class="autoRefresh ? 'bg-emerald-500' : 'bg-slate-400'"
            class="size-1.5 rounded-full"
            aria-hidden="true"
          />
          {{ t(autoRefresh ? 'logs.live' : 'logs.paused') }}
        </span>
      </div>

      <p
        v-if="error"
        role="alert"
        class="shrink-0 border-b border-slate-200/70 bg-red-50/60 px-4 py-3 text-sm text-red-700 dark:border-slate-800/80 dark:bg-red-950/30 dark:text-red-300"
      >
        {{ t('logs.loadFailed') }}
      </p>
      <div v-if="logs?.entries.length" class="min-h-0 flex-1 overflow-y-auto">
        <ul class="divide-y divide-slate-200/70 dark:divide-slate-800/80">
          <li
            v-for="entry in logs.entries"
            :key="entry.id"
            class="grid grid-cols-[max-content_max-content_minmax(0,1fr)] items-start gap-x-3 gap-y-2 px-4 py-3 sm:grid-cols-[8.5rem_3.75rem_minmax(0,1fr)]"
          >
            <time
              :datetime="new Date(entry.timestamp).toISOString()"
              class="self-center font-mono text-xs whitespace-nowrap text-slate-500 dark:text-slate-400"
              >{{ timestamp.format(entry.timestamp) }}</time
            >
            <Tag
              :value="entry.level"
              :severity="severity[entry.level as keyof typeof severity] ?? 'secondary'"
              class="w-fit self-center font-mono text-[11px]!"
            />
            <span
              class="min-w-0 truncate self-center font-mono text-xs text-slate-500 sm:hidden dark:text-slate-400"
              :title="entry.source"
            >
              {{ entry.source }}
            </span>
            <div class="col-span-full min-w-0 sm:col-span-1">
              <span
                class="mb-1 hidden font-mono text-xs break-all text-slate-500 sm:block dark:text-slate-400"
                >{{ entry.source }}</span
              >
              <p class="font-mono text-[13px] leading-relaxed wrap-anywhere whitespace-pre-wrap">
                {{ entry.message }}
              </p>
              <details
                v-if="entry.stackTrace"
                class="mt-2 text-xs text-slate-500 dark:text-slate-400"
              >
                <summary
                  class="w-fit cursor-pointer rounded hover:text-slate-900 dark:hover:text-slate-100"
                >
                  {{ t('logs.stackTrace') }}
                </summary>
                <pre
                  class="mt-2 rounded-md bg-slate-100/80 p-3 leading-relaxed wrap-anywhere whitespace-pre-wrap dark:bg-slate-800/70"
                  >{{ entry.stackTrace }}</pre>
              </details>
            </div>
          </li>
        </ul>
      </div>
      <div
        v-else-if="loading"
        class="grid flex-1 place-content-center p-4"
        role="status"
        :aria-label="t('logs.refresh')"
      >
        <i class="pi pi-spinner pi-spin text-slate-400" aria-hidden="true" />
      </div>
      <p
        v-else-if="!error"
        class="grid flex-1 place-content-center p-4 text-center text-sm text-slate-500 dark:text-slate-400"
      >
        {{ t(filtered ? 'logs.noMatches' : 'logs.empty') }}
      </p>
      <p
        v-if="logs"
        class="shrink-0 border-t border-slate-200/70 px-4 py-2 text-xs text-slate-500 dark:border-slate-800/80 dark:text-slate-400"
      >
        {{ t('logs.retention', { count: logs.capacity }) }}
      </p>
    </div>
  </div>
</template>
