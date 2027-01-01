# Rust 分支维护入口

先执行 `git status -sb`、`git worktree list` 和 `git rev-parse HEAD`。热更新分支是 `codex/rust-desktop`，可能与主线在不同目录。保留任务之外的本地修改。不要把签名材料、真实账户、Cookie、设备标识或抓包写入仓库。

## 处理一个问题

1. 在仓库根目录运行 `python3 scripts/baseline.py quick`，保留报告路径。先检查原有失败，再改代码。
2. 从用户操作、预期和实际结果写出最小复现。缺陷先补一个会失败的测试，再做最小修复。优先沿用模块内的本地 HTTP、临时目录、合成账号和签名测试包。
3. 按下表复跑相关检查。用 `python3 scripts/baseline.py --only wasm-tests` 这样的命令缩小范围。改动跨端协议时同时验证生产者和消费者。
4. 查看 `outputs/baseline/<UTC>/report.json` 的 status、planned 和 results。失败时读对应日志，执行 retry。running、blocked 和缺失的结果都算未验证。不要通过删除用例、去掉断言或降低门槛使测试通过。
5. 交付时说明修改范围、回归用例、实际命令、报告路径和未覆盖的实机或线上风险。推送后对照最终提交检查 CI。合并、签名发布、上传规则与部署按用户授权单独执行。

| 修改位置 | 重点风险 | 建议命令参数 |
| --- | --- | --- |
| rust-provider、rust-core/src/provider | WASM 接口、签名、升级、在播会话和回滚 | full；涉及 APK 再跑 android |
| rust-core 的目录、季播、播放、JNI 或 kotlin-tv/shared-core | 续播、分集匹配、选档、拖动、弹幕 | all 和 tv |
| rust-desktop/src、rust-desktop/ui | 登录、备份、云端隔离、健康状态、交互 | full；涉及原生窗口再看平台 CI |
| kotlin-tv/app、core、打包工具 | 两套音频配置、兼容版本、ABI、登录 | android 和 tv |
| scripts/baseline.py 或工作流 | 测试调度、报告和失败退出码 | all，模拟器流程改动加 tv |

完整命令、环境和验收边界见 [测试基线](docs/testing/rust-baseline.md)。旧版根目录的 npm 测试不覆盖这条 Rust 路径。
