<script>
  import { currentRoute, connectionStatus, settingsPanelOpen, unreadCount } from '../../lib/store.js'

  export let mobileOpen = false
  export let onClose = () => {}
  export let navigate = () => {}

  $: view = $currentRoute === '/topics' ? 'topics' : $currentRoute === '/clients' ? 'clients' : 'messages'

  function formatUnread(n) { return n > 99 ? '99+' : String(n) }

  function handleNavigate(event, path) {
    event.preventDefault()
    navigate(path)
    onClose()
  }
</script>

<svelte:window onkeydown={(e) => { if (e.key === 'Escape' && mobileOpen) onClose() }} />

{#if mobileOpen}
  <button type="button" class="sidebar-overlay" aria-label="关闭菜单" onclick={onClose}></button>
{/if}
<aside class="sidebar" class:mobile-open={mobileOpen}>
  <button class="mobile-close" onclick={onClose} aria-label="关闭菜单">&times;</button>
  <div class="brand">
    <div class="logo-icon" aria-hidden="true">
      <!-- 蝉形(与 Android ic_logo_cicada.xml 同源,白蝉体衬 accent 渐变底) -->
      <svg viewBox="0 0 24 24" width="20" height="20" fill="#fff">
        <g transform="translate(-7.7736 -7.3708) scale(0.366178)">
          <path d="M48.76,28.30 a5.24,5.24 0 1,0 10.48,0 a5.24,5.24 0 1,0 -10.48,0 Z"/>
          <path d="M43.72,26.26 a3.40,3.40 0 1,0 6.79,0 a3.40,3.40 0 1,0 -6.79,0 Z"/>
          <path d="M57.49,26.26 a3.40,3.40 0 1,0 6.79,0 a3.40,3.40 0 1,0 -6.79,0 Z"/>
          <g transform="rotate(6 54 54.97)"><path d="M35.23,59.82 a9.31,24.25 0 1,0 18.62,0 a9.31,24.25 0 1,0 -18.62,0 Z"/></g>
          <g transform="rotate(-6 54 54.97)"><path d="M54.15,59.82 a9.31,24.25 0 1,0 18.62,0 a9.31,24.25 0 1,0 -18.62,0 Z"/></g>
        </g>
      </svg>
    </div>
    <span class="logo-text">知了</span>
  </div>
  <nav class="nav">
    <a class="nav-item" class:active={view === 'messages'} href="#/messages" onclick={(event) => handleNavigate(event, '/messages')}>
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M4 4h16a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z"/><path d="m22 6-10 7L2 6"/></svg>
      <span>消息</span>
      {#if $unreadCount > 0}
        <span class="unread-badge" aria-label="未读 {$unreadCount} 条">{formatUnread($unreadCount)}</span>
      {/if}
    </a>
    <a class="nav-item" class:active={view === 'topics'} href="#/topics" onclick={(event) => handleNavigate(event, '/topics')}>
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M20 7h-4a2 2 0 0 1-2-2V1"/><path d="M4 7V4a2 2 0 0 1 2-2h8l6 6v10a2 2 0 0 1-2 2H4"/><path d="M8 13h8"/><path d="M8 17h6"/></svg>
      <span>主题</span>
    </a>
    <a class="nav-item" class:active={view === 'clients'} href="#/clients" onclick={(event) => handleNavigate(event, '/clients')}>
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="12" cy="8" r="4"/><path d="M20 21a8 8 0 1 0-16 0"/></svg>
      <span>客户端</span>
    </a>
    <div class="nav-spacer"></div>
    <div class="nav-section-label">管理</div>
    <button class="nav-item" onclick={() => settingsPanelOpen.set(true)}>
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83-2.83l.06-.06A1.65 1.65 0 0 0 4.68 15a1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 2.83-2.83l.06.06A1.65 1.65 0 0 0 9 4.68a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 0 1 2.83 2.83l-.06.06A1.65 1.65 0 0 0 19.4 9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></svg>
      <span>设置</span>
    </button>
  </nav>
  <div class="footer">
    <div class="conn-status" class:connected={$connectionStatus === 'connected'} class:connecting={$connectionStatus === 'connecting'}>
      <span class="dot" class:connected={$connectionStatus === 'connected'} class:connecting={$connectionStatus === 'connecting'}></span>
      <span class="conn-label">{$connectionStatus === 'connected' ? '已连接' : $connectionStatus === 'connecting' ? '连接中…' : '离线'}</span>
    </div>
  </div>
</aside>

<style>
  .sidebar { width:220px; flex-shrink:0; background:var(--bg-elevated); border-right:1px solid var(--border); display:flex; flex-direction:column; }
  .mobile-close { display:none; }
  .brand { padding:20px 20px 18px; border-bottom:1px solid var(--border); display:flex; align-items:center; gap:10px; }
  .logo-icon { width:32px; height:32px; background:linear-gradient(135deg,var(--accent),var(--accent-secondary)); border-radius:8px; display:flex; align-items:center; justify-content:center; font-size:16px; font-weight:800; color:var(--text-on-accent-light); }
  .logo-text { font-weight:700; font-size:15px; background:linear-gradient(135deg,var(--text-primary),var(--text-secondary)); -webkit-background-clip:text; -webkit-text-fill-color:transparent; }
  .nav { flex:1; padding:12px 10px; display:flex; flex-direction:column; gap:2px; }
  .nav-spacer { flex:1; }
  .nav-section-label { padding:16px 14px 6px; font-size:10px; font-weight:700; color:var(--text-hint); text-transform:uppercase; letter-spacing:.8px; }
  .nav-item { display:flex; align-items:center; gap:10px; padding:10px 14px; border-radius:var(--radius-sm); color:var(--text-secondary); font-size:13px; font-weight:500; cursor:pointer; border:none; background:none; width:100%; text-align:left; font-family:inherit; transition:all .15s; }
  .nav-item:hover { color:var(--text-primary); background:var(--bg-hover); }
  .nav-item.active { color:var(--accent); background:var(--accent-alpha-8); }
  .nav-item svg { width:18px; height:18px; flex-shrink:0; opacity:.7; }
  .nav-item.active svg { opacity:1; }
  .unread-badge { margin-left:auto; min-width:20px; height:20px; padding:0 6px; border-radius:10px; background:var(--accent); color:var(--text-on-accent); font-size:11px; font-weight:700; line-height:20px; text-align:center; flex-shrink:0; }
  .footer { padding:12px 16px calc(12px + var(--safe-bottom, 0px)); border-top:1px solid var(--border); display:flex; align-items:center; }
  .conn-status { display:flex; align-items:center; gap:8px; font-size:12px; font-weight:500; color:var(--danger); }
  .conn-status.connected { color:var(--accent); }
  .conn-status.connecting { color:var(--warning); }
  .conn-label { color:inherit; }
  .dot { width:10px; height:10px; border-radius:50%; background:var(--danger); transition:all .3s; flex-shrink:0; }
  .dot.connected { background:var(--accent); box-shadow:0 0 10px var(--accent); }
  .dot.connecting { background:var(--warning); animation:pulse 1s infinite; }
  @keyframes pulse { 0%,100%{opacity:1} 50%{opacity:.4} }

  @media (max-width: 640px) {
    .sidebar {
      position: fixed;
      left: -260px;
      top: 0;
      bottom: 0;
      z-index: var(--z-sidebar-mobile);
      transition: left 0.25s ease;
    }
    .sidebar.mobile-open { left: 0; }
    .sidebar-overlay {
      border:none; padding:0; cursor:pointer;
      position: fixed;
      inset: 0;
      background: rgba(0,0,0,0.5);
      z-index: var(--z-overlay-mobile);
    }
    .mobile-close {
      display: flex;
      align-items: center;
      justify-content: center;
      position: absolute;
      top: 8px;
      right: 8px;
      width: 32px;
      height: 32px;
      border: 1px solid var(--border);
      background: var(--bg-elevated);
      color: var(--text-hint);
      border-radius: 8px;
      cursor: pointer;
      font-size: 20px;
    }
  }
</style>
