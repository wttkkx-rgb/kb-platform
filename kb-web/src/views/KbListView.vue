<script setup>
import { onMounted, reactive, ref } from 'vue'
import { kbApi } from '@/api'

/**
 * 知识库列表。接口是 `GET /api/kb`（文档 2.1 第 11 项），**后端还没实现**。
 *
 * 页面结构先按文档 1.5 的分页结构（list / total / pageNum / pageSize / pages）搭好，
 * 等接口上线直接就能用；现在请求会拿到 404 + code=10004，
 * 这里专门用 notImplemented 标志区分「接口不存在」和「真的报错」。
 *
 * ⚠️ 这个判断以前是失效的（2026-10-11 修）：http.js 的 reject 对象上没挂 code/status，
 * 于是 `e.code === 10004` 永远不成立，走 else 显示 axios 的英文原话
 * "Request failed with status code 500" —— 用户截图里那条红字就是它。
 * 根因在后端：未实现的 /api/** 当时返回的是 500/99999 而不是 404/10004，两层都有问题。
 */

const loading = ref(false)
const rows = ref([])
const total = ref(0)
const notImplemented = ref(false)
const errorMessage = ref('')

const query = reactive({ pageNum: 1, pageSize: 10, keyword: '' })

async function load() {
  loading.value = true
  errorMessage.value = ''
  notImplemented.value = false
  try {
    const page = await kbApi.page({ ...query })
    rows.value = page?.list || []
    total.value = page?.total || 0
  } catch (e) {
    rows.value = []
    total.value = 0
    if (e?.code === 10004 || e?.status === 404) {
      notImplemented.value = true
    } else {
      // 必须用 displayMessage：http.js 把它译成了中文，
      // 而 e.message 是 axios 的英文原话（"Request failed with status code 500"）。
      errorMessage.value = e?.displayMessage || e?.message || '加载失败'
    }
  } finally {
    loading.value = false
  }
}

function onSearch() {
  query.pageNum = 1
  load()
}

onMounted(load)
</script>

<template>
  <div>
    <div class="toolbar">
      <h2 class="title">知识库</h2>
      <div class="spacer" />
      <el-input
        v-model="query.keyword"
        placeholder="按名称搜索"
        clearable
        style="width: 220px"
        @keyup.enter="onSearch"
      />
      <el-button @click="onSearch">查询</el-button>
      <el-button type="primary" disabled>新建知识库</el-button>
    </div>

    <div v-if="notImplemented" class="not-implemented">
      <code>GET /api/kb</code> 尚未实现。后端已落地的只有
      <code>/api/health</code>、<code>/api/auth/**</code>、
      <code>/api/depts/**</code>、<code>/api/users/**</code>，
      知识库 / 文档 / 问答三块（<code>modules/kb</code>、<code>modules/doc</code>、
      <code>modules/chat</code>）都还没建，所以下面表格必然是空的 ——
      这一页只是把结构先占住，等接口上线即可直接用。
    </div>

    <el-alert
      v-else-if="errorMessage"
      type="error"
      show-icon
      :closable="false"
      :title="errorMessage"
      style="margin-bottom: 12px"
    />

    <div class="page-card">
      <el-table v-loading="loading" :data="rows" size="default" empty-text="暂无数据">
        <el-table-column prop="id" label="ID" width="180" />
        <el-table-column prop="name" label="名称" min-width="180" />
        <el-table-column prop="visibility" label="可见性" width="110" />
        <el-table-column prop="docCount" label="文档数" width="100" />
        <el-table-column prop="createdAt" label="创建时间" min-width="170" />
        <el-table-column label="操作" width="200">
          <template #default>
            <el-button link type="primary" disabled>详情</el-button>
            <el-button link type="primary" disabled>授权</el-button>
            <el-button link type="danger" disabled>删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <el-pagination
        class="pager"
        background
        layout="total, sizes, prev, pager, next"
        :total="total"
        :current-page="query.pageNum"
        :page-size="query.pageSize"
        :page-sizes="[10, 20, 50, 100]"
        @current-change="(v) => { query.pageNum = v; load() }"
        @size-change="(v) => { query.pageSize = v; query.pageNum = 1; load() }"
      />
    </div>
  </div>
</template>

<style scoped>
.title {
  margin: 0;
  font-size: 18px;
}

.pager {
  margin-top: 14px;
  justify-content: flex-end;
}
</style>
