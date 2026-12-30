package resource

import (
	"crypto/sha256"
	"encoding/hex"
)

// TokenHash8 返回 token 的 8 字符 hex 摘要,口径与 store 包目录分层一致(sha256 前 4 字节)。
func TokenHash8(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:4])
}
