<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Icon } from '@teeetime/teaz-pro-ui'
import { api, errorMessage } from '@/api'
import { eventStyle, type CalendarColors } from '@/colors'
import { timeRange } from '@/dates'
import type { CalendarEvent, CalendarInfo } from '@/types'

const props = defineProps<{
  /** Shown as a modal while set. */
  event: CalendarEvent | null
  calendar: CalendarInfo | undefined
  colors: CalendarColors
  /** Events can be written now (iCloud connected, password accepted). */
  canWrite: boolean
}>()

const emit = defineEmits<{ close: []; edit: [uid: string]; deleted: [] }>()

const dialog = ref<HTMLDialogElement | null>(null)
/** Asking "Delete this event?" instead of showing the actions. */
const confirming = ref(false)
const deleting = ref(false)
const error = ref<string | null>(null)

const changeable = computed(() => !!(props.event?.editable && props.event.uid && props.canWrite))

watch(
  () => props.event,
  (event) => {
    confirming.value = false
    error.value = null
    if (event && !dialog.value?.open) dialog.value?.showModal()
    else if (!event) dialog.value?.close()
  },
)

async function remove() {
  const uid = props.event?.uid
  if (!uid) return
  deleting.value = true
  error.value = null
  try {
    await api.delete(`/api/entries/${encodeURIComponent(uid)}`)
    emit('deleted')
  } catch (e) {
    error.value = errorMessage(e)
    confirming.value = false
  } finally {
    deleting.value = false
  }
}

/** A click on the backdrop lands on the dialog itself, not on its content. */
function onClick(e: MouseEvent) {
  if (e.target === dialog.value && !deleting.value) dialog.value?.close()
}
</script>

<template>
  <dialog
    ref="dialog"
    class="details"
    aria-labelledby="details-title"
    @close="emit('close')"
    @click="onClick"
    @cancel="deleting && $event.preventDefault()"
  >
    <div v-if="event" class="details__body" :style="eventStyle(colors, event.calendarId)">
      <p class="details__calendar">
        <span class="swatch" />
        {{ calendar?.name ?? 'Calendar' }}
      </p>
      <h2 id="details-title" class="details__title">{{ event.title }}</h2>
      <p class="details__line">{{ timeRange(event) }}</p>
      <p v-if="event.location" class="details__line">{{ event.location }}</p>
      <p v-if="!event.editable" class="hint">
        {{
          calendar && !calendar.writable
            ? 'This calendar is read-only.'
            : 'Recurring events and invitations can only be changed in Apple Calendar.'
        }}
      </p>
      <p v-if="error" class="notice notice--error details__error" role="alert">{{ error }}</p>
      <div v-if="confirming" class="details__actions details__confirm" role="group" aria-labelledby="details-confirm">
        <p id="details-confirm" class="details__question">Delete this event, also from iCloud?</p>
        <button type="button" class="btn" :disabled="deleting" @click="confirming = false">Keep</button>
        <button type="button" class="btn details__delete" :disabled="deleting" @click="remove">
          {{ deleting ? 'Deleting…' : 'Delete' }}
        </button>
      </div>
      <form v-else method="dialog" class="details__actions">
        <button
          v-if="changeable"
          type="button"
          class="btn details__ask"
          aria-label="Delete"
          title="Delete"
          @click="confirming = true"
        >
          <Icon name="trash" />
        </button>
        <button v-if="changeable && event.uid" type="button" class="btn" @click="emit('edit', event.uid)">
          <Icon name="pencil" />
          Edit
        </button>
        <button type="submit" class="btn">Close</button>
      </form>
    </div>
  </dialog>
</template>

<style scoped>
.details {
  width: min(420px, calc(100vw - 32px));
  /* The browser centers a modal dialog with margin: auto, which base.css resets to 0. */
  margin: auto;
  padding: 0;
  color: var(--color-text-primary);
  background-color: var(--color-surface);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  box-shadow: 0 12px 32px var(--color-shadow-strong);
}

.details::backdrop {
  background-color: var(--color-shadow-strong);
}

.details__body {
  padding: 20px;
  border-top: 4px solid var(--event-color, var(--color-accent));
}

.details__calendar {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 0.8rem;
  color: var(--color-text-secondary);
}

.details__title {
  margin: 8px 0 12px;
  font-size: 1.2rem;
  font-weight: 700;
  overflow-wrap: anywhere;
}

.details__line {
  margin-top: 4px;
  font-size: 0.9rem;
  color: var(--color-text-secondary);
  overflow-wrap: anywhere;
}

.details__body > .hint {
  margin-top: 12px;
}

.details__actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  align-items: center;
  gap: 8px;
  margin-top: 20px;
}

.details__error {
  margin-top: 12px;
}

/* Delete sits apart from Edit and Close, on the left. */
.details__ask {
  margin-right: auto;
}

.details__question {
  flex: 1 1 100%;
  font-weight: 600;
}

.details__delete,
.details__delete:hover:not(:disabled) {
  color: #ffffff;
  background-color: var(--color-status-critical);
  border-color: var(--color-status-critical);
}

.details__delete:hover:not(:disabled) {
  filter: brightness(1.1);
}
</style>
