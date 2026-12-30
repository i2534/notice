/**
 * webhook 服务端生效的长度上限，本地复刻自服务端校验规则。
 *
 * 出处：server/handlers/webhook.go（`max_title_length` / `max_content_length` 校验）
 * 与 server/config/config.go 的默认值。服务端按 **字符（rune）** 计，超长直接返回
 * 400「title 长度不能超过 N 字符」，不再静默截断——所以客户端要在发送前拦住。
 *
 * 注意：服务端上限可通过 config.yaml 或 MESSAGE_MAX_TITLE_LENGTH 调整；改服务端配置时
 * 需同步这里的常量（与 client/cli/src/send.rs 的 validate_webhook_topic 同一取舍）。
 */
export const MAX_TITLE_CHARS = 50

/**
 * 按 Unicode 码点计数，与 Go 的 `utf8.RuneCountInString` 同口径。
 * 不能用 `String.prototype.length`：那是 UTF-16 码元数，emoji 会被算成 2。
 * @param {unknown} text
 * @returns {number}
 */
export function charCount(text) {
  return [...String(text ?? '')].length
}

/**
 * 标题是否超过服务端上限。
 * @param {unknown} title
 * @param {number} [max]
 * @returns {boolean}
 */
export function titleTooLong(title, max = MAX_TITLE_CHARS) {
  return charCount(title) > max
}
