# 独立取流插件

`rust-provider` 生成一份 Wasm 插件，由 Android TV、Android 手机、macOS 和 Windows 的 Rust 宿主运行。插件负责匿名设备注册的字段、ttEncrypt 加密、请求头、注册地址及响应解析，也负责取流签名、请求构建、模型解析和兼容源选择。宿主负责匿名会话存储、受限 HTTPS 请求、取消和超时，以及媒体读取和解码。插件没有文件、网络或帐号存储的访问接口。

下载并验证成功后，下一次注册或取流会使用新规则，无需重启。已开始的取流保留原规则实例直到本轮结束；Android 的 JNI 租约和桌面的共享引用保证中途不会混用版本。规则通过签名 Wasm 的 `provider_registration_epoch` 导出注册身份版本；修改注册协议并需要重新注册时，递增 `contract::REGISTRATION_EPOCH`。客户端为匿名档案保存该版本，下一次需要身份时发现版本不同会在冷却限制内更新身份；旧请求继续使用原身份。只修复取流模型时保持 epoch 不变，避免无关的重复注册。刷新失败保留原身份，30 秒内不重复刷新。应用验证 Ed25519 签名、接口版本和版本序号，再替换本地指针。运行出错时取消该版本。下一次取流使用上一有效插件或应用的内置实现。已经发出请求时，错误只影响这一轮取流，避免插件和内置实现重复请求。更低版本或已处理的版本不会因回退而重新安装。

初次使用需要升级到支持插件宿主的应用构建。以后在既有网络权限范围内的注册、签名、模型和取流修复可以只发布 `.hgp`。当前接口版本为 ABI 2，旧 ABI 1 插件无法安装。增加宿主网络权限、媒体处理能力、插件接口或系统适配仍须更新客户端。

## 构建和签名

需要 Rust stable、Wasm 目标、Python 3 和 OpenSSL 3 或以上。使用现有的 Ed25519 发布私钥，并给每次插件发布分配递增的整数版本。

```sh
rustup target add --toolchain stable wasm32-unknown-unknown
RUSTUP_TOOLCHAIN=stable python3 rust-provider/package.py \
  --revision 1 --signing-key /private/provider-signing.pem \
  --output outputs/provider-1.hgp
```

应用默认使用仓库 `rust-core/provider-public-key.txt` 的公钥。开发测试时可设置 `HONGGUO_PROVIDER_PUBLIC_KEY` 覆盖为 32 字节 Ed25519 公钥的 64 个十六进制字符；显式空值禁用热更新。它是验证公钥，私钥留在发布机。可从 Ed25519 PEM 提取公钥如下。

```sh
openssl pkey -in /private/provider-signing.pem -pubout -outform DER | tail -c 32 | xxd -p -c 64
```

默认渠道为 `https://raw.githubusercontent.com/N3urda/hongguoTV/provider-updates/stable.hgp`。构建时可用 `HONGGUO_PROVIDER_FEED_URL` 覆盖同仓库的独立 `.hgp` 静态文件路径。渠道直接返回签名的 `.hgp`，发布新版时切换渠道文件即可。TV APK 的 `latest/update.json` 不承担插件分发。签名验证通过前保留当前有效版本；下载失败或尚无已安装规则时使用内置实现。更新沿用客户端选择的 GitHub 直连、镜像或自动线路。

Android TV 和手机在现有更新设置开启时于空闲期间检查插件，也可通过“检查更新”触发。Windows 和 macOS 在启动时后台检查。桌面开发构建也可以本地导入；正在运行的进程在下一次取流时读取新版本。

```sh
hongguo-desktop --install-provider /path/to/provider-1.hgp
hongguo-desktop --provider-status
```

## 验证

核心测试使用本地响应，验证真实编译的 Wasm 能执行注册请求加密和身份解析、生成取流请求、处理空模型回退并匹配分集，同时验证错误签名、接口不兼容、运行失败和版本回放。

```sh
cargo +stable build --manifest-path rust-provider/Cargo.toml --locked \
  --release --target wasm32-unknown-unknown --features guest
cargo +stable test --manifest-path rust-core/Cargo.toml --locked --all-features \
  provider::tests -- --include-ignored
```

Android 的 `LivePlaybackInstrumentation` 提供 `provider-stage`、`provider-resolve` 和 `provider-play` 三个本地验证入口。给调试 APK 配置测试公钥，使用 `adb run-as` 将签名包放在 `files/provider-fixture.hgp`，然后运行 `provider-stage`。运行 `provider-resolve` 时以 `provider_revision` 指定应启用的版本。运行 `provider-play` 时另外提供至少 5 秒的本地 H.264 MP4 到 `files/provider-clip.mp4`，它会用同一播放数据入口验证两集的首帧以及第一集拖动后的继续播放。
