<script>
  import { onDestroy } from 'svelte'
  import { get } from 'svelte/store'
  import { sendWebhook, uploadImages } from '../../lib/api.js'
  import { settings, sendPanelOpen, sendDraft } from '../../lib/store.js'
  import { gzipBase64Encode, ensureWasm } from '../../lib/wasm.js'
  import { MAX_TITLE_CHARS, charCount, titleTooLong } from '../../lib/limits.js'

  export let showToast = () => {}

  // 草稿初值取自 sendDraft store:折叠(CSS 隐藏)/切路由销毁时也不丢未发送内容
  let title = get(sendDraft).title || ''
  let content = get(sendDraft).content || ''
  let topic = get(sendDraft).topic || ''
  let priority = get(sendDraft).priority || 'normal'
  let sending = false
  let bodyEl
  let vvHandler = null

  // 每次编辑同步草稿到 store(不反向订阅 sendDraft,避免循环写入)
  $: sendDraft.set({ title, content, topic, priority })

  // 软键盘弹起、面板收缩后,把字段区滚到底,保证被 tap 的内容输入框仍在可视区内
  // (发送工具栏是不收缩的底栏,不受影响)
  function revealContent() { if (bodyEl) bodyEl.scrollTop = bodyEl.scrollHeight }
  function handleContentFocus() {
    revealContent()
    setTimeout(revealContent, 50)
    setTimeout(revealContent, 300)
    if (window.visualViewport) {
      vvHandler = () => revealContent()
      window.visualViewport.addEventListener('resize', vvHandler)
    }
  }
  function handleContentBlur() {
    if (vvHandler && window.visualViewport) window.visualViewport.removeEventListener('resize', vvHandler)
    vvHandler = null
  }
  // 面板被收起(组件销毁)时不一定触发 blur,主动摘掉 visualViewport 监听,避免泄漏
  onDestroy(handleContentBlur)

  async function handleSend() {
    if (!content.trim() || sending) return
    // 服务端对超长标题直接 400(不再静默截断);这里在发请求前拦住,给出可读原因。
    // 计数用码点(charCount),与服务端 rune 口径一致,不用 title.length(UTF-16 会把 emoji 算成 2)。
    const shownTitle = title.trim() || '通知'
    if (titleTooLong(shownTitle)) {
      showToast(`标题最多 ${MAX_TITLE_CHARS} 个字符（当前 ${charCount(shownTitle)} 个）`, 'error')
      return
    }
    sending = true
    const body = {
      title: shownTitle,
      content: content.trim(),
      topic: topic.trim() || undefined,
    }

    // 内容较长时自动压缩:wasm 就绪直采内核判据(256 标量/字节),否则 JS 降级保留原 >=255 / 编码后长度
    if (await ensureWasm()) {
      const enc = await gzipBase64Encode(body.content)   // 内核判据;null 表示不压缩
      if (enc) { body.content = enc; body.content_encoding = 'gzip+base64' }
    } else if (body.content.length >= 255) {             // JS 降级:保留原 >=255 / 编码后长度
      const encoded = await gzipBase64Encode(body.content)
      if (encoded && encoded.length < body.content.length) {
        body.content = encoded; body.content_encoding = 'gzip+base64'
      }
    }

    // 重要/紧急才携带 extra.priority(普通不带,保持既有请求形态)
    const extra = priority === 'normal' ? undefined : { priority }
    const res = await sendWebhook(
      body.title,
      body.content,
      body.topic,
      $settings.token,
      'web',
      body.content_encoding,
      extra,
    )
    if (res.ok) {
      // 移除乐观更新，等待 MQTT 回环消息（携带服务端时间戳）到达
      // MQTT 回环通常 <100ms，用户感知无延迟
      title = ''; content = ''; topic = ''; priority = 'normal'
      showToast('消息已发送', 'success')
    } else if (res.status === 401) { showToast('认证失败，请重新登录', 'error') }
    else if (res.status === 429) { showToast('请求过于频繁', 'error') }
    else { showToast(res.data?.message || '发送失败', 'error') }
    sending = false
  }

  async function handleUpload() {
    const input = document.createElement('input')
    input.type = 'file'
    input.accept = '.jpg,.jpeg,.png,.gif,.webp,image/*'
    input.multiple = true
    input.onchange = async () => {
      const files = input.files
      if (!files || files.length === 0) return
      showToast('上传中…', 'success')
      const res = await uploadImages(files, $settings.token)
      if (res.ok && res.urls && res.urls.length > 0) {
        const lines = res.urls.map(url => {
          const u = url.startsWith('http') ? url : window.location.origin + (url.startsWith('/') ? url : '/' + url)
          return '![](' + u + ')'
        })
        content = content + (content ? '\n\n' : '') + lines.join('\n')
        showToast('已插入图片', 'success')
      } else {
        showToast(res.data?.message || '上传失败', 'error')
      }
    }
    input.click()
  }
</script>

<!-- 折叠时用 CSS 隐藏而非销毁:组件保持挂载,本地草稿不丢失 -->
<div class="send-panel" class:collapsed={!$sendPanelOpen}>
  <div class="send-body" bind:this={bodyEl}>
    <div class="send-header">
      <h4>发送消息</h4>
      <button class="btn-ghost-sm" onclick={() => sendPanelOpen.set(false)}>收起</button>
    </div>
    <div class="send-row">
      <div class="field">
        <label for="sendTitle">标题<span class="counter" class:over={titleTooLong(title)}>{charCount(title)}/{MAX_TITLE_CHARS}</span></label>
        <input id="sendTitle" type="text" bind:value={title} placeholder="消息标题" />
      </div>
      <div class="field">
        <label for="sendTopic">主题</label>
        <input id="sendTopic" type="text" bind:value={topic} placeholder="留空使用默认" />
      </div>
    </div>
    <fieldset class="priority-field">
      <legend>优先级</legend>
      <div class="priority-options">
        <label class="priority-option">
          <input type="radio" bind:group={priority} value="normal" />
          <span>普通</span>
        </label>
        <label class="priority-option">
          <input type="radio" bind:group={priority} value="important" />
          <span>重要</span>
        </label>
        <label class="priority-option">
          <input type="radio" bind:group={priority} value="urgent" />
          <span>紧急</span>
        </label>
      </div>
    </fieldset>
    <div class="field">
      <label for="sendContent">内容</label>
      <textarea id="sendContent" bind:value={content} placeholder="消息内容… Markdown 格式支持"
        onfocus={handleContentFocus} onblur={handleContentBlur}
        onkeydown={(e) => { if ((e.ctrlKey || e.metaKey) && e.key === 'Enter') { e.preventDefault(); handleSend(); } }}></textarea>
    </div>
  </div>
  <div class="send-toolbar">
    <button class="btn-secondary-sm" onclick={handleUpload}>📷 图片</button>
    <button class="btn-primary" onclick={handleSend} disabled={sending}>
      {sending ? '发送中…' : '发送消息'}
    </button>
    <span class="hint">Ctrl+Enter / Cmd+Enter</span>
  </div>
</div>

<style>
  /* 可收缩 + 字段区内部滚动:软键盘缩短可视高度时面板整体让出空间,
     发送工具栏作为不收缩的底栏始终留在面板底部,发送按钮因此始终可见可点 */
  .send-panel.collapsed { display:none; }
  .send-panel { flex-shrink:1; min-height:0; display:flex; flex-direction:column; border-top:1px solid var(--border); background:var(--bg-elevated); padding:16px 20px calc(18px + var(--safe-bottom, 0px)); }
  .send-body { flex:1 1 auto; min-height:0; overflow-y:auto; }
  .send-header { display:flex; align-items:center; justify-content:space-between; margin-bottom:12px; }
  .send-header h4 { font-size:13px; font-weight:600; color:var(--text-secondary); }
  .send-row { display:flex; gap:12px; margin-bottom:10px; }
  .send-row .field { flex:1; }
  .field { margin-bottom:10px; }
  .field label { display:flex; align-items:baseline; gap:6px; font-size:10px; font-weight:600; color:var(--text-hint); text-transform:uppercase; letter-spacing:.5px; margin-bottom:4px; }
  /* 标题实时字数:让用户在点发送前就看到是否超服务端上限(超限时变警示色,发送会被拦下) */
  .counter { margin-left:auto; letter-spacing:0; font-weight:600; color:var(--text-hint); }
  .counter.over { color:var(--warning); }
  .priority-field { border:none; margin:0 0 10px; padding:0; }
  .priority-field legend { font-size:10px; font-weight:600; color:var(--text-hint); text-transform:uppercase; letter-spacing:.5px; margin-bottom:4px; }
  .priority-options { display:flex; gap:8px; flex-wrap:wrap; }
  .priority-option { display:flex; align-items:center; gap:6px; padding:5px 12px; border:1px solid var(--border); border-radius:var(--radius-sm); font-size:12px; color:var(--text-secondary); cursor:pointer; }
  .priority-option:hover { color:var(--text-primary); border-color:var(--border-light); }
  .priority-option input { accent-color:var(--accent); }
  .priority-option:has(input:checked) { color:var(--text-primary); border-color:var(--accent); background:var(--accent-alpha-8); }
  .field input, .field textarea { width:100%; padding:8px 12px; background:var(--bg-surface); border:1px solid var(--border); border-radius:var(--radius-sm); color:var(--text-primary); font-size:13px; font-family:inherit; outline:none; }
  .field input:focus, .field textarea:focus { border-color:var(--accent); }
  .field textarea { height:66px; resize:vertical; line-height:1.5; }
  .send-toolbar { flex:none; display:flex; align-items:center; gap:8px; flex-wrap:wrap; }
  .btn-primary { padding:7px 18px; border-radius:var(--radius-sm); font-size:13px; font-weight:600; font-family:inherit; border:none; background:var(--accent); color:var(--text-on-accent); cursor:pointer; }
  .btn-primary:hover { filter:brightness(1.1); }
  .btn-primary:disabled { opacity:.4; cursor:not-allowed; transform:none; }
  .btn-secondary-sm { padding:5px 12px; border-radius:var(--radius-sm); font-size:12px; font-weight:500; background:transparent; color:var(--text-secondary); border:1px solid var(--border); cursor:pointer; font-family:inherit; }
  .btn-secondary-sm:hover { color:var(--text-primary); border-color:var(--border-light); }
  .hint { margin-left:auto; font-size:11px; color:var(--text-hint); }
  .btn-ghost-sm { background:none; border:none; color:var(--text-hint); font-size:12px; cursor:pointer; font-family:inherit; }
  .btn-ghost-sm:hover { color:var(--text-primary); }

  @media (max-width: 640px) {
    /* 移动端收紧内边距;显式带出安全区,否则 2 值 shorthand 会把基线的 --safe-bottom 归零 */
    .send-panel { padding:12px 14px calc(12px + var(--safe-bottom, env(safe-area-inset-bottom, 0px))); }
    .send-row { flex-direction:column; }
  }
</style>
