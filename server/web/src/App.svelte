<script>
  import { onMount } from 'svelte'
  import { authenticated, currentRoute, settings } from './lib/store.js'
  import { authCheck } from './lib/api.js'
  import { applyTheme } from './lib/theme.js'
  import AuthView from './views/AuthView.svelte'
  import AuthenticatedLayout from './components/layout/AuthenticatedLayout.svelte'

  // 校验既有 token 期间显示加载态,避免先闪出登录页再跳入主界面
  let checkingAuth = true

  function navigate(path) {
    window.location.hash = '#' + path
    currentRoute.set(path)
  }

  onMount(async () => {
    if (!localStorage.getItem('noticeSettings')) {
      // 默认浅色(对齐 Android 默认亮色);用户切换后经 settings 持久化到 localStorage
      settings.update(s => ({ ...s, theme: 'light' }))
    }
    const s = $settings
    applyTheme(s.theme)

    // Auto-auth if token exists in settings
    // MQTT connection is handled by AuthenticatedLayout on mount
    try {
      if (s.token) {
        const res = await authCheck(s.token)
        if (res.ok) {
          authenticated.set(true)
        }
      }
    } finally {
      checkingAuth = false
    }
  })
</script>

{#if checkingAuth}
  <div class="auth-loading" role="status" aria-live="polite">
    <div class="spinner" aria-hidden="true"></div>
    <p>正在校验登录状态…</p>
  </div>
{:else if !$authenticated}
  <AuthView />
{:else}
  <AuthenticatedLayout {navigate} />
{/if}

<style>
  .auth-loading { flex:1; display:flex; flex-direction:column; align-items:center; justify-content:center; gap:12px; background:var(--bg-deep); color:var(--text-hint); font-size:14px; }
  .spinner { width:28px; height:28px; border-radius:50%; border:3px solid var(--border); border-top-color:var(--accent); animation:spin .8s linear infinite; }
  @keyframes spin { to { transform:rotate(360deg); } }
</style>
