.PHONY: build run test test-e2e clippy clean
BINARY ?= notice-cli
BROKER ?= 127.0.0.1:9091
TOKEN ?= notice123

build:
	cargo build --release

run: ## 快捷监听(默认参数;token 可覆盖;client-id 缺省固定 "cli",多实例请显式 --client-id 区分)
	cargo run -- listen --broker=$(BROKER) --token=$(TOKEN)

test:
	cargo test

test-e2e: ## 端到端(离线恢复/联合流程;需本地 server/broker 运行)
	cargo test --test e2e_offline --test cli_flow --test send_integration

clippy:
	cargo clippy --all-targets -- -D warnings

clean:
	cargo clean
