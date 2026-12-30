<script>
  import { currentFilter, filteredMessages, selectedIds, unreadCount, markAllRead } from '../../lib/store.js'

  const filters = [
    { id: 'all', label: '全部' },
    { id: 'unread', label: '未读' },
    { id: 'today', label: '今天' },
    { id: 'system', label: '通知' },
    { id: 'alert', label: '警告' },
    { id: 'voice', label: '语音' },
  ]

  $: count = $filteredMessages.length

  function formatUnread(n) { return n > 99 ? '99+' : String(n) }

  function toggleSelectAll() {
    const msgIds = $filteredMessages.map(m => m.id)
    selectedIds.update(current => {
      const next = new Set(current)
      const allSelected = msgIds.every(id => next.has(id))
      if (allSelected) msgIds.forEach(id => next.delete(id))
      else msgIds.forEach(id => next.add(id))
      return next
    })
  }
</script>

<div class="filter-bar">
  {#each filters as f}
    <button
      type="button"
      class="filter-pill"
      class:active={$currentFilter === f.id}
      onclick={() => currentFilter.set(f.id)}
    >
      <span>{f.label}</span>
      {#if f.id === 'unread' && $unreadCount > 0}
        <span class="unread-badge" aria-label="未读 {$unreadCount} 条">{formatUnread($unreadCount)}</span>
      {/if}
    </button>
  {/each}
  <div class="spacer"></div>
  <span class="meta-text">{count} 条消息</span>
  {#if $unreadCount > 0}
    <button type="button" class="btn-icon-sm" onclick={markAllRead}>全部标为已读</button>
  {/if}
  <button type="button" class="btn-icon-sm" onclick={toggleSelectAll}>全选</button>
</div>

<style>
  .filter-bar {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 10px 20px;
    border-bottom: 1px solid var(--border);
    flex-shrink: 0;
    background: var(--bg-surface);
  }
  .filter-pill {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    padding: 4px 12px;
    border-radius: 20px;
    border: 1px solid var(--border);
    background: transparent;
    color: var(--text-hint);
    font-size: 12px;
    font-weight: 500;
    cursor: pointer;
    transition: all .15s;
    font-family: inherit;
  }
  .filter-pill:hover { border-color: var(--border-light); color: var(--text-secondary); }
  .filter-pill.active { background: var(--accent-alpha-8); border-color: var(--accent); color: var(--accent); }
  .unread-badge { min-width:18px; height:18px; padding:0 5px; border-radius:9px; background:var(--accent); color:var(--text-on-accent); font-size:11px; font-weight:700; line-height:18px; text-align:center; }
  .spacer { flex: 1; }
  .meta-text { font-size: 11px; color: var(--text-hint); font-weight: 500; }
  .btn-icon-sm {
    background: none;
    border: none;
    color: var(--text-hint);
    font-size: 12px;
    cursor: pointer;
    font-family: inherit;
    padding: 4px 8px;
    border-radius: 4px;
  }
  .btn-icon-sm:hover { color: var(--text-primary); background: var(--bg-hover); }

  @media (max-width: 640px) {
    .filter-pill { font-size: 11px; padding: 3px 8px; }
  }
</style>
