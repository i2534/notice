# 服务端镜像打包与发布(notice-server → GHCR)

> 时间:2026-09-22 · 范围:`server/` 镜像化与发布链路 · 结论:已发布并完成"远端拉取 + 端到端冒烟"

## 1. 发布结果

| 项 | 值 |
|---|---|
| 仓库 | `ghcr.io/i2534/simple-notice` |
| 标签 | `latest`、`78b276e`(构建时 HEAD 提交号) |
| Manifest digest | `sha256:ae1cac33354281f28556a7d4cfc75ec8d067403b7aa2c646710e3aa3fa38627d` |
| 平台 | `linux/amd64`(单架构;本机无 qemu aarch64 binfmt,多架构需先装 qemu-user-static) |
| 镜像大小 | 22.4MB(最终层 = 13.6MB 静态二进制) |
| 可见性 | **public**(2026-09-22 切换;官方文档:容器包改 public 后不可回退) |

## 2. 本机网络事实(实测,决定了方案选择)

| 目标 | 结果 | 证据 |
|---|---|---|
| DockerHub 拉取 | 通 | daemon.json 配了 6 个 registry-mirrors |
| **DockerHub 推送** | **不通** | `curl https://registry-1.docker.io/v2/` → `connect timed out`;`docker push docker.io/...` → `Get "https://registry-1.docker.io/v2/": context deadline exceeded` |
| ghcr.io | 通 | 未认证 401;补齐 `write:packages` scope 后 push 成功 |
| registry.cn-hangzhou.aliyuncs.com / quay.io | 网络可达(401) | 本机无凭证 |
| apk 官方源 | 慢 | `dl-cdn.alpinelinux.org` APKINDEX 19.5s vs `mirrors.aliyun.com` 0.24s |
| goproxy.cn | 通 | 200 |

> 关键结论:**docker 的 registry-mirrors 只服务于 pull,不服务于 push**。"本机能 pull DockerHub 镜像" ≠ "本机能向 DockerHub 推镜像"。
> 若必须发 DockerHub,只有两条路:(a) 在能直连 DockerHub 的网络里执行 `release-image.sh --push`;(b) 加 GitHub Actions 工作流由 GitHub runner 构建推送(需 `DOCKERHUB_USERNAME`/`DOCKERHUB_TOKEN` secrets 与一个 GitHub 仓库)。
> GHCR 推送需要 OAuth token 具备 `write:packages` scope;本次用 `gh auth refresh -h github.com -s write:packages` 补齐(一次浏览器授权)。

## 3. 改动清单(全部在 `server/`)

| 文件 | 变更 | 原因 |
|---|---|---|
| `Dockerfile` | 重写 | 原版把含真实密钥的 `config.yaml` 拷进镜像;另加 fail-fast、非 root、HEALTHCHECK、OCI labels、apk 加速 |
| `.dockerignore` | 重写 | 原版未排除 `web/node_modules`、`web/generated/wasm-target`、`data/`:实测构建上下文 **1.69GB**,过滤后 0.1s 传完 |
| `config.example.yaml` | 新增 | 脱敏模板(`token`/`sign_secret` 置空),补齐了 Makefile 里一直引用却缺失的文件 |
| `docker-compose.yml` | 新增 | 一键部署(端口/卷/healthcheck/日志轮转/`AUTH_TOKEN` 必填校验/`LOG_FILE_PATH` 落盘 + bind mount 权限说明,见 §7) |
| `.env.example` | 新增 | compose 的 token 模板 |
| `scripts/release-image.sh` | 新增 | 构建+冒烟+可选推送一条命令 |

行为变化(部署方需知道):

- 镜像**不再内置 `config.yaml`**,只放 `config.example.yaml`。配置优先级不变:`-c` > `CONFIG_PATH` > 工作目录 `/app/config.yaml`(挂载即生效) > 内置默认值。缺配置且未设 `AUTH_TOKEN` 时,每次启动随机生成 token 并打进日志。
- `ENTRYPOINT` 由 `["./notice-server","-c","config.yaml"]` 改为 `["/app/notice-server"]`(让默认路径探测生效,且可直接追加参数)。
- 容器内以 **uid/gid 1000 (notice)** 运行;bind mount 宿主目录时需保证属主为 1000。

## 4. 复现命令

```bash
# 构建 + 冒烟(不推送)
./server/scripts/release-image.sh --tag v1.0.5

# 构建 + 冒烟 + 推送 :<tag> 与 :latest(需已 docker login ghcr.io)
./server/scripts/release-image.sh --tag v1.0.5 --push

# 手工等价流程
docker login ghcr.io -u i2534                     # 口令用带 write:packages 的 token
docker build --platform linux/amd64 --build-arg VERSION=v1.0.5 -t ghcr.io/i2534/simple-notice:v1.0.5 ./server
docker push ghcr.io/i2534/simple-notice:v1.0.5
```

部署(Docker 或 compose):

```bash
docker run -d --name notice-server -p 9090:9090 -p 9091:9091 -p 9092:9092 \
  -e AUTH_TOKEN=$(openssl rand -hex 24) \
  -v notice-data:/app/data -v notice-logs:/app/logs \
  ghcr.io/i2534/simple-notice:latest

cd server && cp .env.example .env && vi .env && docker compose up -d
```

## 5. 验证证据(实测原始输出)

1. 构建(新 Dockerfile):`docker build` 成功;上下文传输 `0.1s`(旧版 1.69GB / 6.8s)。
2. 镜像自检:`User=notice`;`Entrypoint=[/app/notice-server]`;`Healthcheck=CMD-SHELL wget ... /health`;`ExposedPorts=9090/9091/9092`;镜像内 `/app/config.yaml` 不存在;全盘 grep 真实 `sign_secret` 无残留;`/app/notice-server --version` → `notice-server 78b276e`。
3. 推送:`docker push ghcr.io/i2534/simple-notice:78b276e` → digest `sha256:ae1cac...8627d`。
4. **远端回归**:删除本地镜像 → 从 GHCR 重新 `docker pull`(digest 一致)→ 起容器:
   `/health`=200 `{"status":"ok"}`;`/webhook` 带 token=200;无 token=401;`/`=200;`/messages` 能读回刚投递的消息;`docker top` 显示进程属主 `lan`(=1000,非 root);HEALTHCHECK 约 15s 转 `healthy`(`FailingStreak=0`)。
5. 冒烟已固化进 `release-image.sh`(每次构建自动跑上述 3 个断言,失败即退出非 0)。
6. 改 public 后**匿名拉取**验证:用空凭证目录(`DOCKER_CONFIG=<空目录>`,无 config.json)执行 `docker pull ghcr.io/i2534/simple-notice:latest` 成功且 digest 一致;该镜像起容器 `/health`=200、`/webhook`(带 token)=200。

## 6. 已知问题 / 待办

1. **【安全,需人工处理】`server/config.yaml` 仍被 git 跟踪,且含真实 `resource.sign_secret`**(引入于提交 `6cd5e4e`,已随历史推到 origin)。本次通过 `.dockerignore` 保证它不进任何镜像层,但**仓库历史里的密钥仍然有效**。建议:把 `server/config.yaml` 移出版本控制(改用 `config.example.yaml` + 运行时挂载),并轮换 `RESOURCE_SIGN_SECRET`(轮换会使已签发资源链接在 `url_expiry_seconds` 默认 7 天内失效,建议用 `previous_sign_secret` 过渡)。
2. ~~GHCR 包当前 private~~ **已于 2026-09-22 改为 public**(匿名拉取已实测通过)。备忘:改可见性**只能走网页 UI** —— REST API 对 container 包不提供该端点(同路径 `GET /user/packages/container/simple-notice`=200、`PATCH`=404,换 API 版本头/body 均无效);入口 = 包页面右侧 `Package settings` → Danger Zone → Change visibility。
3. DockerHub 推送在本机不可用(见 §2);`.gitlab-ci.yml` 的 `docker-build` 作业只校验构建、不推送,发布仍需人工操作或在 CI 增加 login/push 步骤。
4. `server/README.md` 的 Docker 小节仍是旧写法(命令仍可用,但没提 compose/发布脚本/非 root/不内置 config.yaml)。
5. 多架构(arm64)未支持:本机缺 qemu binfmt。

## 7. 部署踩坑记录(2026-09-22,群晖 + 本机实测)

### 7.1 bind mount + 非 root 容器 = 无限重启

- **现象**:把 `volumes` 从命名卷改成 `./data:/app/data`、`./logs:/app/logs` 后,容器 `restart: unless-stopped` 无限重启,`ExitCode=1`；日志:
  `审计 pepper 加载失败 ... open data/audit.pepper: permission denied` / `资源索引打开失败 ... mkdir data/resources: permission denied`。
- **原因**:镜像以 uid 1000(`notice`) 运行,而宿主目录属主通常不是 1000。rootless Docker 更明显:
  `/etc/subuid = lan:100000:65536` ⇒ 容器 uid 1000 实际对应宿主 **101000**,宿主自己的目录在容器内显示为 `root:root 755`。
- **实测对比**(同镜像、同目录):

  | 配置 | 容器内可写? | 结果 |
  |---|---|---|
  | 默认(镜像 USER notice=1000) | NOT_WRITABLE | ExitCode=1,重启循环 |
  | `user: "0:0"` | WRITABLE | running,health ok,`./data` 文件属主 root(群晖)/宿主用户(本机 rootless) |
  | 命名卷 | — | running,health ok(容器内 `notice:notice`) |
  | `--userns=host` + 1000 | NOT_WRITABLE | 无效 |

- **解法**:① `user: "0:0"`(最省事);② 命名卷(跨 rootful/rootless 无坑);③ `chown` 宿主目录给容器实际 uid(rootless 本机为 101000)。

### 7.2 `./logs` 里没有日志 ≠ 没在记录

- 镜像不内置 `config.yaml`,代码默认 `log.file_path=""` ⇒ **默认只输出到容器 stdout**,`docker compose logs -f` 能看到。
- 实测:不设 `LOG_FILE_PATH` 时 `docker logs` 31 行、宿主 `./logs` **0 个文件**;设 `LOG_FILE_PATH=logs/server.log` 后出现 `server-2026-09-22.log`(8816 字节)。
- **文件名带日期**:`server-YYYY-MM-DD.log`(轮转 writer 生成),别找 `server.log`。
- `logger.Init` 中控制台走 `os.Stdout`(无缓冲),仅文件writer 用 `bufio`(5s flush)⇒ "控制台也没有日志"通常不是镜像问题,先查容器名、日志驱动与 `LOG_CONSOLE_LEVEL`。
- 仓库 `server/docker-compose.yml` 已据此补上 `LOG_FILE_PATH` 与 bind mount 权限说明。
