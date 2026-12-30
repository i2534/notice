# Web 移动端修复分支部署说明(2026-09-29)

## 现状:本分支未部署

- 线上仍是**旧包**:引用 `index-Db_bO1dj.js` / `index-BkTWfK6B.css`,
  内容 sha256 旧值 `6e9edc47…` / `7a85dbcb…`。
- 本分支(`feat/web-mobile-unread`)只做了本地构建与单测验证,**未部署、未 push**;
  线上用户看不到任何修复效果。

## 部署步骤(需用户授权)

1. `cd server/web && npm run build`
   —— 现在会**自动**附带产物守卫 `check:css`,输出末尾必须出现
   `ok: 1 个 CSS,无媒体查询范围语法`。
2. `cd server && go build`
   —— 新的 `server/web/dist` 经 `go:embed` 编进二进制。
3. 按你们的部署方式替换线上(替换二进制/镜像,或只覆盖静态资源)。

## 部署后核对

```bash
curl -sS https://<域名>/                                  # 看页面引用的 assets 文件名
sha256sum server/web/dist/index.html server/web/dist/assets/index-*.js server/web/dist/assets/index-*.css
curl -sS https://<域名>/assets/<新文件名> | sha256sum      # 与本地同名文件比对
```

> **以重建后本地 sha256 为准,下表仅供对照。** 换 Node / Vite 版本重新构建,
> 文件名与 hash 都可能变化。
>
> 下表取自本次分支 fix 波之后、按上面第 1 步 `npm run build` 重建的本地产物
> (HEAD 9b8aa94 + 本波修复);前一版报告的 `index-QeFP35vO.js` 已被取代。
> JS/CSS 文件名由内容哈希决定,而 JS 里引用了 wasm 绑定,故重新执行
> `npm run build:wasm`(`generated/` 为构建产物、不入库)后文件名与 hash 会再变。

| 文件 | 本分支本次构建 sha256 |
|---|---|
| `server/web/dist/index.html` | `226a894edfcf642083c6e6f1cc5ccd1d02b5388ca6dde81dd640dc9e186d8ef6` |
| `server/web/dist/assets/index-CbLAdiU0.js` | `af0bceeeb81eb8f543f24de0a03618c3d46d690bac94648c378d742341c1f936` |
| `server/web/dist/assets/index-Cvlrr6J_.css` | `63461ef515811286ecf59a70eb43131e6b8b7fe9d0347e12d6ee3a252da0c1b5` |

## 部署后建议复跑的真机判据

- `#app` 高度 == `window.innerHeight`
- `fabRect.bottom <= visualViewport.height`
- `document.elementFromPoint(FAB 中心)` 命中 FAB
- IME 弹起时 `.send-toolbar .btn-primary` 可见可点
