<script setup lang="ts">
import { computed } from 'vue'
import { BookOpen, CheckCircle2 } from 'lucide-vue-next'
import type { RecordData } from '../api'

const props = defineProps<{ result: RecordData; collecting: string; caseId?: string }>()
const emit = defineEmits<{ collect: [resultId: string]; view: [caseId: string] }>()
const eligible = computed(() => {
  const { status, score, output } = props.result
  return status === 'SUCCEEDED' && score?.state === 'SCORED' && score.passed === false
    && typeof output === 'string' && output.trim().length > 0
})
</script>

<template>
  <button v-if="eligible && caseId !== undefined" type="button" class="text-button collected"
    :title="caseId ? '查看已收录的案例' : '打开失败案例库'" @click.stop="emit('view', caseId)">
    <CheckCircle2 :size="14"/>已收录 · {{ caseId ? '查看案例' : '查看案例库' }}
  </button>
  <button v-else-if="eligible" type="button" class="text-button collect" :disabled="!!collecting"
    @click.stop="emit('collect', result.id)">
    <BookOpen :size="14"/>{{ collecting === result.id ? '收录中…' : '加入回归库' }}
  </button>
</template>

<style scoped>
.collect { color: #3857c4; }
.collected { color: #23765e; }
.collect:disabled { opacity: .6; cursor: wait; }
</style>
