# 红果 TV

面向 Android TV 的短剧客户端，针对大屏观看和遥控器操作设计。

![首页预览与封面导航](docs/screens/home.png)

- **浏览与播放**：聚焦时展开封面，从预览过渡到全屏播放。返回后恢复原卡片焦点和列表位置。
- **遥控器交互**：高亮区分操作焦点，勾号标记当前剧集。返回键逐层关闭菜单和播控。
- **人声增强**：默认播放器在本地实时提取人声，提供六档混合比例，减少循环配乐对对白的干扰。

## 在 macOS 上构建

安装 Python 3、Ninja、CMake、Qt 6.12.0 的 macOS 和 Android arm64 套件（含 Multimedia 与 ShaderTools）、Android OpenSSL 3、JDK 17 和 21、Android SDK（Build Tools 36.0.0、NDK 28.2.13676358）。需要本机 Android 调试证书。

在仓库根目录执行，路径按实际安装调整：

```sh
export QT_ROOT="$HOME/Qt/6.12.0"
export QT_SSL="$HOME/Qt/android_openssl/ssl_3/arm64-v8a"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export JAVA17_HOME=$(/usr/libexec/java_home -v 17)
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
./build-qt-tv.sh
"$QT_ROOT/macos/bin/qmltestrunner" -platform offscreen -input qt-tv/experiments/qt-quick/tests/qml
```

输出为 `work/tv/hongguo-tv-qt-n3.apk`。测试包启用本地调试探针，仅用于开发测试。

## 来源与许可

参见 [GPL-3.0](licenses/GPL-3.0-only.txt) 和[第三方声明](THIRD_PARTY_NOTICES.md)。

## 分模块验证

在仓库根目录运行。桥接测试使用 JDK 17，原生测试需要 Qt Quick 和 Qt Test。下面的检查不会生成或发布 Android 安装包。

```sh
./kotlin-tv/gradlew -p kotlin-tv :qt-bridge:test :qt-bridge:qtJars
qmltestrunner -platform offscreen -input qt-tv/experiments/qt-quick/tests/qml
cmake -S qt-tv/experiments/qt-quick/tests/native -B work/tv/native-tests
cmake --build work/tv/native-tests
ctest --test-dir work/tv/native-tests --output-on-failure
```

简繁转换默认读取仓库内的示例。可用环境变量 `HONGGUO_CONTENT_VECTORS` 指定外部对照数据。
