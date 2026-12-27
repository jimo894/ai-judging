<script setup lang="ts">
import { computed } from 'vue'
import { getRunStatusGuide, type RunStatusInput } from '../../modules/runs/runStatus'

// Vue 默认会把未传入的 Boolean prop 转为 false；这里保留缺失信息。
const props = withDefaults(defineProps<RunStatusInput>(), {
  cancelRequested: undefined,
})

const guide = computed(() => getRunStatusGuide({
  status: props.status,
  requestCount: props.requestCount,
  maxRequests: props.maxRequests,
  cancelRequested: props.cancelRequested,
}))
</script>

<template>
  <section class="panel" aria-label="运行状态说明">
    <div class="panel-heading">
      <div>
        <h2>
          <span class="pill" :class="guide.level">{{ guide.title }}</span>
        </h2>
        <p>{{ guide.description }}</p>
      </div>
    </div>
    <div class="panel-heading">
      <div>
        <h2>
          <span class="pill" :class="guide.budget.level">{{ guide.budget.title }}</span>
        </h2>
        <p>{{ guide.budget.description }}</p>
      </div>
    </div>
  </section>
</template>
