<script>
  import ConnectionBanner from '../components/layout/ConnectionBanner.svelte'
  import FilterBar from '../components/layout/FilterBar.svelte'
  import MessageList from '../components/messages/MessageList.svelte'
  import BatchBar from '../components/messages/BatchBar.svelte'
  import SendFab from '../components/send/SendFab.svelte'
  import SendPanel from '../components/send/SendPanel.svelte'

  export let showToast = () => {}
  export let showConfirm = () => {}
</script>

<div class="messages-view">
  <ConnectionBanner />
  <FilterBar />
  <BatchBar {showToast} {showConfirm} />
  <MessageList />
  <!-- SendPanel 始终挂载、折叠时 CSS 隐藏,未发送草稿不被销毁 -->
  <SendPanel {showToast} />
  <SendFab />
</div>

<style>
  .messages-view { flex:1; display:flex; flex-direction:column; overflow:hidden; position:relative; }
</style>
