import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import * as ElementPlusIconsVue from '@element-plus/icons-vue'

import 'element-plus/dist/index.css'
import '@/styles/index.css'

import App from './App.vue'
import router from './router'

const app = createApp(App)

// 图标全量注册，模板里就能直接写 <el-icon><Search /></el-icon>。
// 骨架阶段图省事；将来要压体积可以改成按需引入（unplugin-vue-components + unplugin-icons）。
for (const [name, component] of Object.entries(ElementPlusIconsVue)) {
  app.component(name, component)
}

// 顺序有讲究：router 的全局守卫里会 useUserStore()，
// 而 Pinia 必须先装到 app 上（app.use(pinia) 内部会 setActivePinia），
// 否则首次导航时守卫里拿不到 active pinia，直接抛 getActivePinia was called but there was no active Pinia。
app.use(createPinia())
app.use(router)
app.use(ElementPlus, { locale: zhCn })

app.mount('#app')
