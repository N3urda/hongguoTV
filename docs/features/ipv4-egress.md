# 网络出口协议（仅 IPv4 兜底）

分支基于 2026-12-23 获取的 `origin/main`：`2ee8394`。

## 背景

小米电视（MiTV-MFFU0，Android 14 / HyperOS）实机反馈：首页显示缓存、榜单预加载正常，但详情页与找剧页持续「请求超时」，封面加载失败。同一网络下手机与电脑访问相同接口正常。

排查结论（2026-12-23，实机 + 路由器 API 取证）：

- 电视 DNS 解析正常（`api5-normal-*.fqnovel.com` → 国内 CDN IPv4，ping 约 12ms），IPv4 TCP 443 直连即通。
- 路由器（二级 DHCP，WAN 挂光猫）以 Native 模式向 LAN 下发公网 IPv6 前缀（RA），但 IPv6 上游不通：电视 `ping6` 公共 DNS 与红果 CDN 的 AAAA 地址全部丢包。
- 复现时抓取应用进程 `/proc/net/tcp6`：唯一连接停留在 SYN_SENT，对端为 `2408:8742:31ff:3:8000:0:b00:10b:443`（`hongguoduanju.com` 的 AAAA 记录之一），TCP 握手无应答。
- 症状差异与源码一致：详情/发现页共用默认客户端 `connectTimeout=15s`，而 UI 加载死线同为 15 秒（`MainActivity` 详情等待），AAAA 首选把预算耗尽，轮不到 IPv4 回退；榜单客户端 `rankHttp` 为 8 秒连接超时，能在 15 秒 callTimeout 内回退 IPv4，因此「看起来半好用」。
- 在路由器上关闭 IPv6 后（`ipv6_mode=off`），电视全局 v6 地址撤销，同一剧集 2.2 秒出首帧，discovery 预加载恢复成功。

结论：这不是接口废弃或 DNS 污染，而是「半残 IPv6」网络环境。路由侧修复（关闭或修好 IPv6）是根治手段，但用户往往无法立即改动路由器；应用需要一个本机兜底开关。

## 界面

- 设置 → 播放 → 「网络出口 · 自动 / 仅 IPv4」，位于「播放线路」之后，附一行用途说明。
- 默认「自动」：完全沿用现状（系统解析顺序，IPv6 优先时先试 IPv6）。
- 「仅 IPv4」：所有域名解析只保留 A 记录。选择即保存到本机并立即生效；同时清理目录客户端的空闲连接，避免复用旧协议连接。
- 该开关影响内容、播放、封面、评论、账户与更新检查的 OkHttp 客户端；不影响局域网伴机直连（字面 IP 不经过滤）。

## 实现与边界

- `core/EgressPreference`：全局 `@Volatile` 偏好 + 包装 `Dns.SYSTEM` 的过滤器。OkHttp 为每个新连接重新查询 Dns，因此切换对新建连接即时生效，无需重建客户端。
- 仅 IPv4 且域名只有 AAAA 记录时抛 `UnknownHostException`：属于既有 `PlayRetryPlan.temporary` 临时故障，走既有换路重试；不会静默回退到可能黑洞的 IPv6。
- 不修改任何超时、重试预算、签名与线路轮换逻辑；AUTO 路径字节级不变。
- 视频媒体读取复用同一 OkHttp 客户端（`RemoteVideo`），同样受控。

## 验证

- 单元测试：`EgressPreferenceTest`（AUTO 透传、IPv4 过滤、AAAA-only 抛 UnknownHost 且归类临时故障、字面 IP 透传、同一 Dns 实例切换即生效、标签契约）；`ViewingPreferencesTest` 新增持久化解码用例（默认 AUTO、显式选择、非法值回退）。
- 本地检查（macOS arm64，JDK 17 / SDK 36 / NDK 27.1.12297006）：`:core:test` 496 项、`:app:testDebugUnitTest` legacy 554 项 + platform 465 项全部通过；`:app:lintDebug`、`:app:assembleDebug` 两种 `-PlegacyAudio` 变体成功；`kotlin-tv/tools` 34 项合同测试与 `verify_audio_packages.py debug` 通过。
- 实机根因验证在 0.16.37 上进行（路由侧关闭 IPv6 前后对比）；本分支 APK 的电视实机安装验收待维护者或后续反馈确认，不将 JVM 测试等同于硬件验证。
