# 红果 TV · Qt Quick

Qt Quick 负责界面、遥控器导航、音视频渲染和离线文件管理。Android 应用启动时通过 JNI 创建 Kotlin 服务，使用进程内的回环接口访问目录、搜索、账号、记录和播放源。

- `Main.qml`：页面导航、焦点、播放器与预览的切换。
- `ui/Store.qml`：分页、选集、预取和续播。
- `runtime.cpp`：服务启动、请求调度和响应解析。
- `offlinelibrary.cpp`：下载、续播和删除。单集上限 256 MiB，总上限 2 GiB，保留 128 MiB 可用空间。
- `dialogueaudio.cpp`：GTCRN 人声提取与原声混合。

## 验证

在本目录运行：

```sh
"$QT_ROOT/macos/bin/qmltestrunner" -platform offscreen -input tests/qml
```

接口测试位于 Kotlin 工程的 `qt-bridge` 模块。旧版访客和账号记录分别从应用私有目录的 `core/library.json` 和 `core/accounts/<uid>/library.json` 读取。
