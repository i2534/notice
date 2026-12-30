package handlers

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"path/filepath"
	"strings"
	"time"

	"notice-server/config"
	"notice-server/logger"
	"notice-server/ratelimit"
	"notice-server/resource"
)

// requestScheme 返回请求的协议（https 或 http）。在反向代理后优先读 X-Forwarded-Proto。
// 原定义在 handlers/image.go,硬切时随 image.go 的删除一并迁入本文件(实现逐字不变)。
func requestScheme(r *http.Request) string {
	if proto := r.Header.Get("X-Forwarded-Proto"); proto != "" {
		if strings.EqualFold(strings.TrimSpace(proto), "https") {
			return "https"
		}
		if strings.EqualFold(strings.TrimSpace(proto), "http") {
			return "http"
		}
	}
	if r.TLS != nil {
		return "https"
	}
	return "http"
}

// ResourceHandlers 承载统一资源出入口的两个端点。
type ResourceHandlers struct {
	cfg       *config.Config
	store     resource.Store
	index     *resource.Index
	signer    *resource.Signer
	lifecycle *resource.Lifecycle
	limiter   *ratelimit.Limiter
	now       func() time.Time
}

// NewResourceHandlers 构造 handler。
func NewResourceHandlers(cfg *config.Config, st resource.Store, ix *resource.Index, sg *resource.Signer, lc *resource.Lifecycle, limiter *ratelimit.Limiter) *ResourceHandlers {
	return &ResourceHandlers{cfg: cfg, store: st, index: ix, signer: sg, lifecycle: lc, limiter: limiter, now: time.Now}
}

func (h *ResourceHandlers) writeJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}

func (h *ResourceHandlers) fail(w http.ResponseWriter, status int, msg string) {
	h.writeJSON(w, status, map[string]any{"success": false, "message": msg})
}

type uploadedResource struct {
	ID        string `json:"id"`
	URL       string `json:"url"`
	Size      int64  `json:"size"`
	MIME      string `json:"mime"`
	Kind      string `json:"kind"`
	Dedup     bool   `json:"dedup"`
	ExpiresAt int64  `json:"expires_at"`
}

// Upload 处理 POST /api/res。
func (h *ResourceHandlers) Upload(w http.ResponseWriter, r *http.Request) {
	rc := &h.cfg.Resource
	if !rc.Enabled {
		http.NotFound(w, r)
		return
	}
	clientIP := ratelimit.GetClientIP(r)
	attempted := ExtractToken(r)
	if h.limiter != nil && h.limiter.IsBlocked(clientIP, attempted) {
		h.fail(w, http.StatusTooManyRequests, "请求过于频繁,请稍后再试")
		return
	}
	if r.Method != http.MethodPost {
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}
	if !ValidateToken(r, h.cfg.Auth.Token) {
		if h.limiter != nil {
			h.limiter.RecordFailure(clientIP, attempted)
		}
		h.fail(w, http.StatusUnauthorized, "认证失败")
		return
	}
	if h.limiter != nil {
		h.limiter.RecordSuccess(clientIP)
	}

	r.Body = http.MaxBytesReader(w, r.Body, rc.MaxUploadTotalBytes)
	// 内存阈值固定为 4MB（超过部分由 multipart 落临时文件），总请求体仍由 MaxBytesReader 限制。
	if err := r.ParseMultipartForm(4 << 20); err != nil {
		if strings.Contains(err.Error(), "request body too large") {
			h.fail(w, http.StatusRequestEntityTooLarge, "请求体过大")
			return
		}
		h.fail(w, http.StatusBadRequest, "请求体格式错误")
		return
	}
	// 无论后续成功还是提前返回，都必须清掉 multipart 落盘的临时文件。
	defer r.MultipartForm.RemoveAll()
	files := r.MultipartForm.File["file"]
	if len(files) == 0 {
		h.fail(w, http.StatusBadRequest, "缺少 file 字段")
		return
	}
	if len(files) > rc.MaxFilesPerRequest {
		h.fail(w, http.StatusBadRequest, fmt.Sprintf("文件数超过上限 %d", rc.MaxFilesPerRequest))
		return
	}
	// 阶段一:全量只读校验,任一非法即整请求 400,不落任何盘。
	kinds := make([]string, len(files))
	exts := make([]string, len(files))
	for i, fh := range files {
		ext := strings.ToLower(filepath.Ext(fh.Filename))
		kind, ok := rc.KindForExt(ext)
		if !ok {
			h.fail(w, http.StatusBadRequest, "不允许的扩展名: "+fh.Filename)
			return
		}
		// ?kind= 只能消歧,不能放宽白名单
		if forced := r.URL.Query().Get("kind"); forced != "" && rc.AllowedExt(forced, ext) {
			kind = forced
		}
		if fh.Size > rc.MaxBytesForKind(kind) {
			h.fail(w, http.StatusRequestEntityTooLarge, "文件超过该类型上限: "+fh.Filename)
			return
		}
		kinds[i], exts[i] = kind, ext
	}

	base := requestScheme(r) + "://" + r.Host
	exp := h.now().Add(time.Duration(rc.URLExpirySeconds) * time.Second)
	out := make([]uploadedResource, 0, len(files))
	// usedSnapshot 是配额预检读到的"当前已用字节",用于 507 响应体报告真实用量(-1 表示还没读过)
	usedSnapshot := int64(-1)
	for i, fh := range files {
		f, err := fh.Open()
		if err != nil {
			h.fail(w, http.StatusInternalServerError, "服务器错误")
			return
		}
		// 配额预检(基于计数器快照):真正判定仍在 Upsert 事务内。
		// 目的是让明显超限的请求在落盘之前就被拒,避免"507 却写了盘"。
		if rc.QuotaBytes > 0 {
			if _, used, err := h.index.Stats(); err == nil {
				usedSnapshot = used
				if used >= rc.QuotaBytes {
					_ = f.Close()
					if h.lifecycle != nil {
						h.lifecycle.Notify()
					}
					h.writeJSON(w, http.StatusInsufficientStorage, map[string]any{
						"success": false, "message": "资源配额已满", "used": used, "quota": rc.QuotaBytes,
					})
					return
				}
			}
		}

		id, sha, size, dedup, err := h.store.Put(r.Context(), f)
		_ = f.Close()
		if err != nil {
			logger.Error("资源落盘失败", "error", err)
			h.fail(w, http.StatusInternalServerError, "服务器错误")
			return
		}
		delta := size
		isNew := true
		mime := mimeForExt(exts[i])
		now := h.now()
		meta := resource.Meta{
			ID: id, SHA256: sha, Size: size, MIME: mime, Ext: exts[i], Kind: kinds[i],
			CreatedAt: now.Unix(), LastAccessAt: now.Unix(),
			AccessExpiresAt: exp.Unix(),
			GCDeadline:      now.Add(time.Duration(rc.OrphanLeaseSeconds) * time.Second).Unix(),
		}
		if dedup {
			// dedup=true 只说明 blob 已存在。索引缺失是 spec §8.4 承认的瞬态
			// (rename 之后、索引事务之前崩溃):此时必须按**新资源**处理,
			// 否则在对账收敛(blob mtime>1h 且孤儿占比达标)之前,同内容重传会持续 500。
			old, err := h.index.Get(id)
			switch {
			case err == nil:
				if old.Size != size {
					logger.Error("资源 id 冲突:同 id 不同大小", "id", id, "old_size", old.Size, "new_size", size)
					h.fail(w, http.StatusInternalServerError, "服务器错误")
					return
				}
				// dedup 只刷新访问窗口,**不重置 gc_deadline**(否则反复重传就能给资源续命)
				meta.GCDeadline = old.GCDeadline
				meta.CreatedAt = old.CreatedAt
				delta = 0
				isNew = false
			case errors.Is(err, resource.ErrResourceNotFound):
				logger.Warn("blob 已存在但资源索引缺失,按新资源重建索引", "id", id)
				// 保留 orphan 租约;delta=size、isNew=true:索引此前从未记过它
			default:
				logger.Error("读取资源索引失败", "error", err)
				h.fail(w, http.StatusInternalServerError, "服务器错误")
				return
			}
		}
		if err := h.index.Upsert(meta, delta, isNew, rc.QuotaBytes, rc.QuotaBytesPerToken, resource.TokenHash8(h.cfg.Auth.Token)); err != nil {
			if errors.Is(err, resource.ErrQuotaExceeded) {
				// 事务已回滚:把刚落盘的 blob 删掉,保证"507 不写盘"
				if !dedup {
					_ = h.store.Delete(r.Context(), id)
				}
				if h.lifecycle != nil {
					h.lifecycle.Notify()
				}
				// 报告真实已用量(预检快照;按 token 配额触发时回落到当前快照)
				used := usedSnapshot
				if used < 0 {
					if _, cur, err := h.index.Stats(); err == nil {
						used = cur
					}
				}
				h.writeJSON(w, http.StatusInsufficientStorage, map[string]any{
					"success": false, "message": "资源配额已满", "used": used, "quota": rc.QuotaBytes,
				})
				return
			}
			logger.Error("资源索引写入失败", "error", err)
			h.fail(w, http.StatusInternalServerError, "服务器错误")
			return
		}
		u, err := h.signer.SignURL(base, id, exp, exts[i])
		if err != nil {
			h.fail(w, http.StatusInternalServerError, "服务器错误")
			return
		}
		out = append(out, uploadedResource{ID: id, URL: u, Size: size, MIME: mime, Kind: kinds[i], Dedup: dedup, ExpiresAt: exp.Unix()})
	}
	h.writeJSON(w, http.StatusOK, map[string]any{"success": true, "resources": out})
}

// Read 处理 GET/HEAD /api/res/<id>/<exp>/<sig>.<ext>。
func (h *ResourceHandlers) Read(w http.ResponseWriter, r *http.Request) {
	rc := &h.cfg.Resource
	if !rc.Enabled {
		http.NotFound(w, r)
		return
	}
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}
	p, err := resource.ParseReadPath(r.URL.Path)
	if err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	if !h.signer.Verify(p.ID, p.ExpSeg, p.Sig, h.now()) {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	meta, err := h.index.Get(p.ID)
	if err != nil || meta.Ext != p.Ext {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	blob, info, err := h.store.Open(r.Context(), p.ID)
	if err != nil {
		if errors.Is(err, resource.ErrBlobNotFound) {
			resource.CountMissingBlob()
		}
		w.WriteHeader(http.StatusNotFound)
		return
	}
	defer blob.Close()
	w.Header().Set("Content-Type", meta.MIME)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("ETag", "\""+meta.ID+"\"")
	w.Header().Set("Cache-Control", fmt.Sprintf("public, max-age=%d", rc.CacheMaxAgeSeconds))
	_ = h.index.TouchAccess(p.ID, h.now().Unix(), time.Hour)
	http.ServeContent(w, r, p.ID, info.ModTime, blob)
}

// mimeForExt 是白名单映射:只认扩展名,绝不嗅探内容,也绝不采信客户端 Content-Type。
func mimeForExt(ext string) string {
	switch strings.ToLower(ext) {
	case ".jpg", ".jpeg":
		return "image/jpeg"
	case ".png":
		return "image/png"
	case ".gif":
		return "image/gif"
	case ".webp":
		return "image/webp"
	case ".m4a":
		return "audio/mp4"
	case ".mp3":
		return "audio/mpeg"
	case ".webm":
		return "audio/webm"
	case ".ogg":
		return "audio/ogg"
	case ".wav":
		return "audio/wav"
	default:
		return "application/octet-stream"
	}
}
