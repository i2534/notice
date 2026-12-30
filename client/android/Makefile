# client/android/Makefile — Android 构建链入口(转发到 build-all.sh)
# 用法: make -C client/android build
.PHONY: build
build:
	bash build-all.sh

# 快速路径: 纯 UI(Kotlin/资源)改动, 宿主直跑 Gradle(增量约 1-3 秒, 对比完整链路约 3 分钟)
# 用法: make -C client/android ui
#       make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest"
.PHONY: ui
ui:
	bash rebuild-ui.sh $(GRADLE_ARGS)

# 一键准备快路径的机器本地环境(SDK + local.properties, 幂等, 无需联网)
# 换机器 / 换新克隆 / local.properties 丢失时跑一次即可
.PHONY: ui-setup
ui-setup:
	bash setup-host-sdk.sh

# Espresso 交互测试(需要连着真机/模拟器; 不进 CI——CI 无设备)
#
# 必须带 -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true:
#   否则 connectedDebugAndroidTest 跑完会**卸载** App 与测试 APK(AGP 默认清理),
#   真机上的 App 数据(消息库/连接配置/加密 token)会一并被清掉。
# 只想跑一个用例:
#   make -C client/android ui-test GRADLE_ARGS=":app:connectedDebugAndroidTest \
#     -Pandroid.testInstrumentationRunnerArguments.class=com.notice.android.UiInteractionTest#notifySwitchTogglesAndPersists"
.PHONY: ui-test
ui-test:
	bash rebuild-ui.sh -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true $(GRADLE_ARGS) :app:connectedDebugAndroidTest
