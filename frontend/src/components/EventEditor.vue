<script setup lang="ts">
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { Switch } from '@teeetime/teaz-pro-ui'
import { api, errorMessage } from '@/api'
import { eventStyle, type CalendarColors } from '@/colors'
import { addDays, clockLabel, daysBetween, nowMinutes, today } from '@/dates'
import type { CalendarInfo, Entry, EntryInput } from '@/types'

/** A new event on a day, or a change to the event with this UID. */
export type EditorTarget = { uid: null; day: string } | { uid: string }

const props = defineProps<{
  /** Shown as a modal while set. */
  target: EditorTarget | null
  calendars: CalendarInfo[]
  colors: CalendarColors
}>()

const emit = defineEmits<{ close: []; saved: [entry: Entry] }>()

const dialog = ref<HTMLDialogElement | null>(null)
const titleInput = ref<HTMLInputElement | null>(null)
const loading = ref(false)
const saving = ref(false)
const error = ref<string | null>(null)

// All-day: endDay is the last day (inclusive) here, the API's end is the day after.
const form = reactive({
  calendarId: null as number | null,
  title: '',
  location: '',
  notes: '',
  allDay: false,
  startDay: '',
  startTime: '09:00',
  endDay: '',
  endTime: '10:00',
})

const isNew = computed(() => props.target?.uid === null)
const writable = computed(() => props.calendars.filter((c) => c.writable))
const calendarId = computed(() => form.calendarId ?? writable.value[0]?.id ?? 0)

/** Minutes since a fixed day, so start and end compare and shift across days. */
const EPOCH = '2000-01-01'
function minutes(day: string, time: string): number {
  const [h, m] = time.split(':').map(Number)
  return daysBetween(EPOCH, day) * 1440 + (h ?? 0) * 60 + (m ?? 0)
}
function fromMinutes(total: number): { day: string; time: string } {
  return { day: addDays(EPOCH, Math.floor(total / 1440)), time: clockLabel(((total % 1440) + 1440) % 1440) }
}

const invalidRange = computed(() =>
  form.allDay
    ? form.endDay < form.startDay
    : minutes(form.endDay, form.endTime) < minutes(form.startDay, form.startTime),
)

function setRange(start: number, end: number) {
  const s = fromMinutes(start)
  const e = fromMinutes(end)
  // Set together, so the watcher below sees one change of the start.
  Object.assign(form, { startDay: s.day, startTime: s.time, endDay: e.day, endTime: e.time })
}

/** A new event: the next full hour today, 9:00 on other days; one hour long. */
function fresh(day: string) {
  const hour = day === today() ? Math.min(Math.floor(nowMinutes() / 60) + 1, 23) : 9
  const start = minutes(day, clockLabel(hour * 60))
  Object.assign(form, { calendarId: writable.value[0]?.id ?? null, title: '', location: '', notes: '', allDay: false })
  setRange(start, start + 60)
}

function fill(entry: Entry) {
  Object.assign(form, {
    calendarId: entry.calendarId,
    title: entry.title,
    location: entry.location ?? '',
    notes: entry.notes ?? '',
    allDay: entry.allDay,
  })
  if (entry.allDay) {
    Object.assign(form, { startDay: entry.start, endDay: addDays(entry.end, -1), startTime: '09:00', endTime: '10:00' })
  } else {
    setRange(minutes(entry.start.slice(0, 10), entry.start.slice(11, 16)), minutes(entry.end.slice(0, 10), entry.end.slice(11, 16)))
  }
}

// Moving the start moves the end with it, so the duration stays.
let skipShift = false
watch(
  () => [form.startDay, form.startTime] as const,
  ([day, time], [oldDay, oldTime]) => {
    if (skipShift || !oldDay || !day || !time || !oldTime) return
    const delta = minutes(day, time) - minutes(oldDay, oldTime)
    if (!delta) return
    if (form.allDay) {
      form.endDay = addDays(form.endDay, Math.round(delta / 1440))
    } else {
      const end = fromMinutes(minutes(form.endDay, form.endTime) + delta)
      form.endDay = end.day
      form.endTime = end.time
    }
  },
)

watch(
  () => props.target,
  async (target) => {
    if (!target) {
      dialog.value?.close()
      return
    }
    error.value = null
    skipShift = true
    if (target.uid === null) {
      fresh(target.day)
    } else {
      loading.value = true
      try {
        fill(await api.get<Entry>(`/api/entries/${encodeURIComponent(target.uid)}`))
      } catch (e) {
        error.value = errorMessage(e)
      } finally {
        loading.value = false
      }
    }
    await nextTick()
    skipShift = false
    if (!dialog.value?.open) dialog.value?.showModal()
    titleInput.value?.focus()
  },
)

async function save() {
  if (!props.target || invalidRange.value || !form.title.trim()) return
  const body: EntryInput = {
    calendarId: calendarId.value,
    title: form.title,
    location: form.location.trim() || null,
    notes: form.notes.trim() || null,
    allDay: form.allDay,
    start: form.allDay ? form.startDay : `${form.startDay}T${form.startTime}`,
    end: form.allDay ? addDays(form.endDay, 1) : `${form.endDay}T${form.endTime}`,
  }
  saving.value = true
  error.value = null
  try {
    const entry =
      props.target.uid === null
        ? await api.post<Entry>('/api/entries', body)
        : await api.put<Entry>(`/api/entries/${encodeURIComponent(props.target.uid)}`, body)
    emit('saved', entry)
  } catch (e) {
    error.value = errorMessage(e)
  } finally {
    saving.value = false
  }
}

/** A click on the backdrop lands on the dialog itself, not on its content. */
function onClick(e: MouseEvent) {
  if (e.target === dialog.value && !saving.value) dialog.value?.close()
}
</script>

<template>
  <dialog
    ref="dialog"
    class="editor"
    aria-labelledby="editor-title"
    @close="emit('close')"
    @click="onClick"
    @cancel="saving && $event.preventDefault()"
  >
    <form v-if="target" class="editor__body" :style="eventStyle(colors, calendarId)" @submit.prevent="save">
      <h2 id="editor-title" class="editor__heading">{{ isNew ? 'New event' : 'Edit event' }}</h2>

      <p v-if="error" class="notice notice--error" role="alert">{{ error }}</p>
      <p v-if="loading" class="editor__loading">Loading…</p>

      <fieldset class="editor__fields" :disabled="loading || saving">
        <div class="form-row">
          <label class="label" for="editor-name">Title</label>
          <input id="editor-name" ref="titleInput" v-model="form.title" class="field" required maxlength="255" />
        </div>

        <div v-if="isNew && writable.length > 1" class="form-row">
          <label class="label" for="editor-calendar">Calendar</label>
          <select id="editor-calendar" v-model.number="form.calendarId" class="field">
            <option v-for="calendar in writable" :key="calendar.id" :value="calendar.id">{{ calendar.name }}</option>
          </select>
        </div>

        <div class="form-row">
          <Switch v-model="form.allDay">All day</Switch>
        </div>

        <div class="form-row">
          <span id="editor-start" class="label">{{ form.allDay ? 'First day' : 'Starts' }}</span>
          <div class="editor__when" :class="{ 'editor__when--day': form.allDay }" role="group" aria-labelledby="editor-start">
            <input v-model="form.startDay" class="field" type="date" required aria-label="Start date" />
            <input v-if="!form.allDay" v-model="form.startTime" class="field" type="time" required aria-label="Start time" />
          </div>
        </div>

        <div class="form-row">
          <span id="editor-end" class="label">{{ form.allDay ? 'Last day' : 'Ends' }}</span>
          <div class="editor__when" :class="{ 'editor__when--day': form.allDay }" role="group" aria-labelledby="editor-end">
            <input
              v-model="form.endDay"
              class="field"
              type="date"
              required
              aria-label="End date"
              :aria-invalid="invalidRange"
              aria-describedby="editor-range"
            />
            <input
              v-if="!form.allDay"
              v-model="form.endTime"
              class="field"
              type="time"
              required
              aria-label="End time"
              :aria-invalid="invalidRange"
              aria-describedby="editor-range"
            />
          </div>
          <p v-if="invalidRange" id="editor-range" class="hint editor__invalid">Ends before it starts.</p>
        </div>

        <div class="form-row">
          <label class="label" for="editor-location">Location</label>
          <input id="editor-location" v-model="form.location" class="field" maxlength="500" />
        </div>

        <div class="form-row">
          <label class="label" for="editor-notes">Notes</label>
          <textarea id="editor-notes" v-model="form.notes" class="field" maxlength="5000" rows="3" />
        </div>
      </fieldset>

      <p class="hint">Saved to your iCloud calendar, so it shows up on your Apple devices too.</p>

      <div class="editor__actions">
        <button type="button" class="btn" :disabled="saving" @click="dialog?.close()">Cancel</button>
        <button type="submit" class="btn btn--primary" :disabled="loading || saving || invalidRange || !form.title.trim()">
          {{ saving ? 'Saving…' : 'Save' }}
        </button>
      </div>
    </form>
  </dialog>
</template>

<style scoped>
.editor {
  width: min(460px, calc(100vw - 32px));
  max-height: calc(100dvh - 32px);
  /* The browser centers a modal dialog with margin: auto, which base.css resets to 0. */
  margin: auto;
  padding: 0;
  color: var(--color-text-primary);
  background-color: var(--color-surface);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  box-shadow: 0 12px 32px var(--color-shadow-strong);
}

/* Native date/time pickers and their icons follow the theme, not the OS. */
:global(:root[data-theme='dark']) .editor,
:global(:root[data-theme='dark-blue']) .editor {
  color-scheme: dark;
}

.editor::backdrop {
  background-color: var(--color-shadow-strong);
}

.editor__body {
  padding: 20px;
  border-top: 4px solid var(--event-color, var(--color-accent));
}

.editor__heading {
  margin-bottom: 16px;
  font-size: 1.2rem;
  font-weight: 700;
}

.editor__loading {
  margin-bottom: 12px;
  color: var(--color-text-secondary);
}

.editor__fields {
  min-width: 0;
  margin: 0;
  padding: 0;
  border: 0;
}

/* Date and time side by side; the time only as wide as it needs. */
.editor__when {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 7.5rem);
  gap: 8px;
}

.editor__when--day {
  grid-template-columns: minmax(0, 1fr);
}

.editor__invalid {
  color: var(--color-text-primary);
}

.editor__invalid::before {
  content: '';
  display: inline-block;
  width: 8px;
  height: 8px;
  margin-right: 6px;
  background: var(--color-status-critical);
}

.editor__body > .hint {
  margin-top: 16px;
}

.editor__actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 20px;
}
</style>
