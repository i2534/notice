package broker

import (
	mqtt "github.com/mochi-mqtt/server/v2"
	"github.com/mochi-mqtt/server/v2/packets"
)

// MetricsSink 由外部注入的计数接口;broker 不依赖任何具体指标库。
type MetricsSink interface {
	AuthFailure(channel string)
	RateLimitBlock(channel string)
	ACLViolation(direction string)
	MessagePublished()
	MessageStored()
}

// MetricsHook 统计经 broker 入口发布的消息(排除 $ 前缀系统主题)。
type MetricsHook struct {
	mqtt.HookBase
	sink MetricsSink
}

func (h *MetricsHook) ID() string { return "metrics" }

func (h *MetricsHook) Provides(b byte) bool { return b == mqtt.OnPublish }

// OnPublish 在消息分发前计数。
// $ 前缀为服务端/客户端探活等系统主题,不计入 published;
// Dup 为真表示客户端重传(mochi 对入站包不做去重),按 spec「ingress 计一次,重传不重复」跳过。
func (h *MetricsHook) OnPublish(cl *mqtt.Client, pk packets.Packet) (packets.Packet, error) {
	if h.sink == nil {
		return pk, nil
	}
	if len(pk.TopicName) > 0 && pk.TopicName[0] != '$' && !pk.FixedHeader.Dup {
		h.sink.MessagePublished()
	}
	return pk, nil
}
