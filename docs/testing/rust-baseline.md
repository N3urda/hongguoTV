# Rust 分支测试基线

从仓库根目录运行。日常改动从 quick 开始，跨端改动用 all。需要电视验收时另跑 tv，使用新建的临时模拟器。

```sh
python3 scripts/baseline.py quick
python3 scripts/baseline.py all --list
python3 scripts/baseline.py all
python3 scripts/baseline.py tv
```

| 入口 | 实际执行 | 适用环境 |
| --- | --- | --- |
| quick（默认） | 测试工具自检、三个 Rust crate 格式和测试、桌面 JS 语法、所有顶层 *.test.mjs | Python 3.10+、Git、Rust stable 1.92+、rustfmt、Node 22 |
| full | quick 加三个 crate 的 Clippy、编译真实 WASM、三项宿主集成、models / web / android-jni 分组 | 额外安装 clippy、wasm32-unknown-unknown |
| android | 发布工具的模拟测试、两套 Gradle 单测、Lint、Debug 构建和四份 APK 的 ABI、音频与最低 SDK 校验 | macOS 或 Linux，JDK 17、SDK 36、NDK、四个 Rust Android 目标 |
| all | full 和 android，按顺序执行 | 上述环境的并集 |
| tv | 构建兼容版及测试 APK，在 Android TV 34 验证 JNI、续播、选档、Range、发现、弹幕、主界面和 #241 账户保存 | Android 环境另加模拟器、硬件加速、TV 镜像和空闲的 5584/5585 端口 |

首次构建可能下载工具链、Maven 依赖和编解码组件。日常检查无须真实账户、发布凭据或线上片源。桌面测试采用无窗口配置。模拟器会启动真实应用，应用可能发起常规网络请求。

## 准备环境

```sh
rustup toolchain install stable --profile minimal --component rustfmt,clippy
export RUSTUP_TOOLCHAIN=stable
rustup target add wasm32-unknown-unknown
# Android 额外需要
rustup target add aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android
sdkmanager 'platform-tools' 'platforms;android-36' 'build-tools;36.0.0' 'ndk;27.1.12297006'
# tv 额外需要。Intel/AMD 主机将 arm64-v8a 换成 x86_64
sdkmanager 'emulator' 'system-images;android-34;android-tv;arm64-v8a'
```

将 JAVA_HOME 和 ANDROID_HOME 导出到环境，或在根目录被 Git 忽略的 `.env.baseline` 中各写一行 `变量名=绝对路径`。环境变量优先，不加引号，不执行 shell。tv 需要 SDK 下的 `cmdline-tools/latest/bin/avdmanager`。模拟器使用独立目录和随机名称，安装前核对 AVD 名称。若端口冲突，先查占用，勿清空已有设备。

## 阅读结果

每轮打印独立目录 `outputs/baseline/<UTC>/`。先读 summary.md，再将 report.json 交给 AI。JSON 包含提交、工作区是否有变更、平台、工具版本、计划、各步命令、状态、耗时、用例数、日志路径和复跑命令。日志可能带有本地路径，分享前检查。工作区有改动时，提交号不能完全代表这次被测代码。

- 退出码 0 表示所选范围通过。任一步失败返回非零，独立检查继续，依赖失败的步骤显示 blocked。中断时以已落盘的结果为准。
- Rust 的多组特性有重复用例，Android 两套构建也共享 core。用例数按组阅读。Gradle 可复用缓存，数量来自对应 JUnit XML，排除 skipped。平台音频包最低 API 23，不跑 API 21/22 的 Robolectric 用例。
- 热更新失败先跑 `python3 scripts/baseline.py --only wasm-tests`，它会重新执行构建步骤。APK 检查用 `--only apk-audio`，会先跑两套构建。桌面交互用 `--only ui-tests`。
- 新增 Rust 用例放在对应模块，桌面脚本放在 rust-desktop/tests 下。调整关键测试名称时同步维护脚本的 REQUIRED 和相关断言。修改调度逻辑时运行 `python3 scripts/baseline.py --only runner`。

## 自动检查与专项验收

GitHub Actions 的 Verify Rust desktop 运行 full，Verify Kotlin standalone APK 运行 android。下载 rust-baseline 或 kotlin-native-verification 查看报告和日志。Windows 安装卸载、macOS 打包、Kotlin 跨平台模块保留独立任务，按最终提交查结果。

tv 使用合成账户注入生成和导入失败，真实调用 Android Keystore。写入和读回在两个 instrumentation 进程中执行，并覆盖更新与清除。仅在同时看到成功标记和原始成功状态码时通过。该项未覆盖实体电视厂商系统、设备重启、真实扫码或硬件解码。

macOS 钥匙串需解锁后单独运行 `cargo test --manifest-path rust-desktop/Cargo.toml --locked native_login_store_round_trip -- --ignored`。实网目录与取流见 [独立工作流](../../.github/workflows/rust-catalog-contract.yml)。真实播放、跨季切换、遥控器长短按和音画同步需要另行在目标设备复测，记录型号、系统、版本、样本和结果。参阅 [Android 验收](../../kotlin-tv/README.md) 与 [规则包验收](../../rust-provider/README.md)。
