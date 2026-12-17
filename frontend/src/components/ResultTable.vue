<script setup>
defineProps({ data: { type: Object, required: true } })
</script>

<template>
  <div class="result-table">
    <div class="table-scroll">
      <table>
        <thead>
          <tr><th v-for="c in data.columns" :key="c">{{ c }}</th></tr>
        </thead>
        <tbody>
          <tr v-for="(row, i) in data.rows" :key="i">
            <td v-for="(v, j) in row" :key="j">{{ v === null ? 'NULL' : v }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <div class="table-foot">
      {{ data.row_count }} 行<span v-if="data.truncated">（已截断）</span>
    </div>
  </div>
</template>
