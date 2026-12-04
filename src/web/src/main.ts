import { createApp } from 'vue'
import { createPinia } from 'pinia'

import App from './App.vue'
import router from './router'
import { useAuthStore } from './stores/auth'
import { useThemeStore } from './stores/theme'
import './assets/main.css'
import './assets/auth.css'

const app = createApp(App)
const pinia = createPinia()

app.use(pinia)
const theme = useThemeStore(pinia)
theme.initialize()

const auth = useAuthStore(pinia)
app.use(router)
void auth.initialize()

app.mount('#app')