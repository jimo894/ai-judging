<script setup lang="ts">
import { evidenceLabels, type ReasonEvidence } from '../modules/failureTracking'
defineProps<{ proposal: ReasonEvidence }>()
</script>

<template>
  <div v-if="proposal.evidence?.length || proposal.checks?.length" class="reason-evidence">
    <section v-if="proposal.evidence?.length">
      <strong>依据摘录</strong>
      <dl v-for="(item, i) in proposal.evidence" :key="i">
        <dt>{{ evidenceLabels[item.field] }}</dt><dd>{{ item.quote }}</dd>
      </dl>
    </section>
    <section v-if="proposal.checks?.length">
      <strong>建议排查项</strong>
      <ul><li v-for="(check, i) in proposal.checks" :key="i">{{ check }}</li></ul>
    </section>
  </div>
</template>

<style scoped>
.reason-evidence { display: grid; grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr); gap: 12px; margin: 12px 0; }
section { font-size: 13px; padding: 14px; line-height: 1.65; overflow-wrap: anywhere; background: white; border: 1px solid #e2e9f5; border-radius: 8px; }
dl { display: grid; grid-template-columns: 5em minmax(0, 1fr); margin: 8px 0 0; }
dt { color: #607491; font-size: 12px; }
dd { margin: 0; white-space: pre-wrap; }
ul { padding-left: 18px; margin: 8px 0 0; }
li + li { margin-top: 5px; }
@media (max-width: 680px) { .reason-evidence { grid-template-columns: minmax(0, 1fr); } }
</style>
