<script>
  import { connectionStatus } from '../../lib/store.js'
  import { connectionBannerText } from '../../lib/connection.js'

  // F2:未连接时标注「列表为历史/缓存,非实时」;文案与判定在 lib/connection.js(有单测)。
  $: text = connectionBannerText($connectionStatus)
</script>

{#if text}
  <div class="conn-banner" role="status">{text}</div>
{/if}

<style>
  .conn-banner {
    flex: none;
    padding: 6px 12px;
    font-size: 12px;
    line-height: 1.5;
    color: var(--text-hint, #9aa0a6);
    background: var(--bg-elevated, #1f2430);
    border-bottom: 1px solid var(--border, #333a45);
  }
</style>
