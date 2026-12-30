<script>
  import { settings, settingsPanelOpen } from '../../lib/store.js'
  import { applyTheme } from '../../lib/theme.js'
  import { connect } from '../../lib/mqtt.js'
  import { mergeConnectionSettings } from '../../lib/connection.js'

  // 连接相关字段用**本地草稿**:编辑期间不改全局 settings ——
  // 否则每敲一个字符都会触发持久化与"活动连接"相关的副作用,而且关闭面板不保存时也不会回退。
  // 只有「保存并重连」才把草稿写进 settings 并触发 connect。
  let draft = { ...$settings }

  function update(key, val) {
    if (key === 'theme' || key === 'maxMessages') {
      // 纯显示项:保持"即时生效 + 即时持久化"的原有体验
      settings.update(s => ({ ...s, [key]: val }))
      if (key === 'theme') applyTheme(val)
      return
    }
    draft = { ...draft, [key]: val }
  }

  function handleSave() {
    // broker/token 缺一就不提交:否则会出现"settings 里是新 token、却没有对应连接",
    // 而历史轮询用 $settings.token 拉消息 → 把新服务器的消息写进旧服务器的缓存 key。
    if (!draft.broker || !draft.token) {
      settingsPanelOpen.set(false)
      return
    }
    // 只提交连接三字段:draft 里的 theme/maxMessages 是打开面板时的旧快照,
    // 整份覆盖会把之后改过的主题回滚(见 lib/connection.js 的说明与用例)
    settings.update(s => mergeConnectionSettings(s, draft))
    connect(draft.broker, draft.topic, draft.token)
    settingsPanelOpen.set(false)
  }
</script>

<button type="button" class="overlay" aria-label="关闭设置" onclick={() => settingsPanelOpen.set(false)}></button>
<div class="panel" role="dialog" aria-modal="true" aria-label="设置">
  <div class="header">
    <h3>设置</h3>
    <button type="button" class="close-btn" aria-label="关闭设置" onclick={() => settingsPanelOpen.set(false)}>&times;</button>
  </div>
  <div class="body">
    <div class="group">
      <div class="group-label">连接</div>
      <div class="field">
        <label for="sBroker">Broker 地址</label>
        <input id="sBroker" type="text" value={draft.broker} oninput={(e) => update('broker', e.target.value)} />
        <span class="hint">支持 ws:// wss:// 协议</span>
      </div>
      <div class="field">
        <label for="sTopic">订阅主题</label>
        <input id="sTopic" type="text" value={draft.topic} oninput={(e) => update('topic', e.target.value)} />
      </div>
      <div class="field">
        <label for="sToken">认证 Token</label>
        <input id="sToken" type="password" value={draft.token} oninput={(e) => update('token', e.target.value)} />
      </div>
    </div>
    <div class="group">
      <div class="group-label">显示</div>
      <div class="field">
        <label for="sTheme">界面主题</label>
        <select id="sTheme" value={$settings.theme} onchange={(e) => update('theme', e.target.value)}>
          <option value="dark">暗色</option>
          <option value="light">亮色</option>
        </select>
      </div>
      <div class="field">
        <label for="sCache">最大缓存消息</label>
        <input id="sCache" type="number" value={$settings.maxMessages} oninput={(e) => update('maxMessages', parseInt(e.target.value) || 200)} />
      </div>
    </div>
    <button type="button" class="save-btn" onclick={handleSave}>保存并重连</button>
  </div>
</div>

<style>
  .overlay { border:none; padding:0; cursor:pointer; position:fixed; inset:0; background:rgba(0,0,0,.5); z-index:var(--z-overlay-panel); backdrop-filter:blur(4px); }
  .panel { position:fixed; top:0; right:0; width:min(380px, 100vw); height:100dvh; background:var(--bg-elevated); border-left:1px solid var(--border); z-index:var(--z-panel); display:flex; flex-direction:column; box-shadow:var(--shadow-lg); }
  .header { display:flex; align-items:center; justify-content:space-between; padding:18px 20px; border-bottom:1px solid var(--border); }
  .header h3 { font-size:15px; font-weight:700; }
  .close-btn { width:32px; height:32px; border-radius:8px; border:1px solid var(--border); background:transparent; color:var(--text-hint); cursor:pointer; font-size:22px; display:flex; align-items:center; justify-content:center; }
  .close-btn:hover { background:var(--bg-hover); color:var(--text-primary); }
  .body { flex:1; padding:20px; overflow-y:auto; }
  .group { margin-bottom:24px; }
  .group-label { font-size:10px; font-weight:700; text-transform:uppercase; letter-spacing:.8px; color:var(--text-hint); margin-bottom:12px; }
  .field { margin-bottom:14px; }
  .field label { display:block; font-size:12px; color:var(--text-secondary); margin-bottom:4px; font-weight:500; }
  .field input, .field select { width:100%; padding:9px 12px; background:var(--bg-surface); border:1px solid var(--border); border-radius:var(--radius-sm); color:var(--text-primary); font-size:13px; font-family:inherit; outline:none; }
  .field input:focus { border-color:var(--accent); }
  .hint { font-size:11px; color:var(--text-hint); margin-top:4px; display:block; }
  .save-btn { width:100%; padding:10px; background:var(--accent); color:var(--text-on-accent); border:none; border-radius:var(--radius-sm); font-size:14px; font-weight:600; cursor:pointer; }
  .save-btn:hover { filter:brightness(1.1); }
</style>
