#!/bin/sh
# 便捷启动(默认:本机 broker + 监听 notice/#);环境变量可覆盖
if [ -z "$BROKER" ]; then BROKER=127.0.0.1:9091; fi
if [ -z "$TOKEN" ]; then TOKEN=notice123; fi
if [ -z "$TOPIC" ]; then TOPIC=notice/#; fi
exec "$(dirname "$0")/../target/release/notice-cli" listen --broker="$BROKER" --token="$TOKEN" --topic="$TOPIC" "$@"
