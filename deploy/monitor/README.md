# 独立取流监测服务

健康页可独立常驻运行，无需保持桌面播放器打开。服务提供私有管理页和公开只读状态页，不开放账号、播放器或个人资料接口。私有管理页地址含访问标识，持久化在数据目录的 `monitor-token`；重启容器或升级程序后地址保持不变。公开页位于 `/status/`，只展示脱敏后的可用性结果。

## fnOS / Docker

在仓库根目录构建：

```sh
docker buildx build --platform linux/amd64 --load -f deploy/monitor/Dockerfile -t hongguo-monitor:local .
```

将 `compose.yaml` 和 `.env.example` 放到 NAS 项目目录，后者复制为 `.env`，填写 NAS 的局域网 IP、端口和 **SSD 上的绝对数据路径**。数据目录需要允许所选 UID/GID 写入；默认容器以 65532:65532 运行。不要把持久数据放到容器可写层，也不要把发布私钥放入镜像或数据目录。

```sh
docker compose --env-file .env up -d --no-build
docker logs hongguo-monitor
```

启动日志会显示实际页面地址，请保存到浏览器收藏夹。该地址含访问标识，不应发布到公开日志或文档。所有历史、每日检查时间、Webhook 配置和已验证规则保存在 SSD 数据目录。页面内配置每日检查和 Webhook；每轮检查前使用 GitHub 渠道规则更新结果。停止容器会取消正在执行的检查并保存状态。

`MONITOR_ORIGIN` 必须与私有管理页地址的协议、主机和端口完全一致，例如 `http://192.168.1.10:9173`。服务不会信任任意 Host、Origin 或转发头。若对私有管理页使用反向代理，填写它的准确来源并让代理保留该 Host；URL 中的访问标识仍须保留。

## 公开只读状态页

局域网内可访问 `http://NAS-IP:9173/status/`。需要通过独立域名公开时，在 `.env` 设置 `MONITOR_PUBLIC_ORIGIN=https://status.example.com`，对应容器环境变量 `HONGGUO_MONITOR_PUBLIC_ORIGIN`。该值必须是准确的 HTTPS 来源，不含路径、查询参数或通配符；留空表示不接受额外的公开域名。已有 `MONITOR_ORIGIN` 和 SSD 数据挂载保持原值。

反向代理仅转发 `/status/` 及其子路径，并保留准确的公开 Host 和 Origin。公开接口为 `/status/api/health`，不提供设置、启动检查、Webhook、历史内部详情或播放器接口；公开域名访问私有管理路径会被拒绝。不要把私有管理 URL 添加到公开导航；SunPanel 应链接公开的 `/status/` 地址。

升级时替换镜像并重新创建该服务容器，保留同一个数据目录和 `monitor-token`，即可保留管理地址、检查历史、每日 09:00 等现有设置。

## 本机独立进程

```sh
HONGGUO_MONITOR_DATA_DIR=/absolute/path/to/monitor-data \
  cargo run --manifest-path rust-desktop/Cargo.toml --no-default-features -- --monitor
```

默认只监听 `127.0.0.1:9173`。显式配置 `HONGGUO_MONITOR_BIND=0.0.0.0:9173` 时必须同时设置准确的 `HONGGUO_MONITOR_ORIGIN`，才允许局域网访问。SIGTERM 或 Ctrl+C 会停止服务；桌面原来的 `--serve` 仍使用临时地址，适合开发调试。
