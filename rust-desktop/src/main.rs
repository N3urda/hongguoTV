// SPDX-License-Identifier: GPL-3.0-only
#![cfg_attr(
    all(target_os = "windows", not(debug_assertions)),
    windows_subsystem = "windows"
)]

use anyhow::{Context, Result};
use hongguo_desktop::{library, server};

fn main() {
    if let Err(error) = run() {
        eprintln!("{error}");
        #[cfg(target_os = "windows")]
        if std::env::args_os().nth(1).is_none() {
            show_start_error(&error.to_string());
        }
        std::process::exit(1);
    }
}

#[cfg(target_os = "windows")]
fn show_start_error(message: &str) {
    use windows_sys::Win32::UI::WindowsAndMessaging::{MB_ICONERROR, MB_OK, MessageBoxW};

    let title: Vec<u16> = "红果短剧".encode_utf16().chain([0]).collect();
    let message: Vec<u16> = message.encode_utf16().chain([0]).collect();
    // Both strings are terminated and stay alive until the dialog closes.
    unsafe {
        MessageBoxW(
            std::ptr::null_mut(),
            message.as_ptr(),
            title.as_ptr(),
            MB_ICONERROR | MB_OK,
        );
    }
}

fn run() -> Result<()> {
    let args: Vec<_> = std::env::args().skip(1).collect();
    if matches!(args.first().map(String::as_str), Some("--version" | "-V")) {
        println!("hongguo-desktop {}", env!("CARGO_PKG_VERSION"));
        return Ok(());
    }
    if matches!(args.first().map(String::as_str), Some("--help" | "-h")) {
        println!(
            "hongguo-desktop [--serve | --monitor | --version | --install-provider PATH | --provider-status]\n--serve  临时本机桌面服务\n--monitor  独立取流健康监测服务，默认 127.0.0.1:9173\n监测配置：HONGGUO_MONITOR_DATA_DIR、HONGGUO_MONITOR_BIND、HONGGUO_MONITOR_ORIGIN"
        );
        return Ok(());
    }
    let data_dir = library::data_directory()?;
    let provider_dir = data_dir.join("playback-provider");
    if let [command, package] = args.as_slice()
        && command == "--install-provider"
    {
        let store = hongguo_playback::provider::ProviderStore::configured(&provider_dir)?
            .context("此构建没有配置取流插件发布公钥")?;
        match store.install_file(package.as_ref())? {
            Some(revision) => println!("已保存取流规则 {revision}，下一次取流时生效"),
            None => println!("取流插件版本已处理"),
        }
        return Ok(());
    }
    if args.as_slice() == ["--provider-status"] {
        let revision = hongguo_playback::provider::ProviderStore::configured(&provider_dir)?
            .and_then(|store| store.active())
            .map(|plugin| plugin.revision());
        match revision {
            Some(revision) => println!("取流插件 {revision}"),
            None => println!("使用内置取流"),
        }
        return Ok(());
    }
    let serve = args.as_slice() == ["--serve"];
    let monitor = args.as_slice() == ["--monitor"];
    anyhow::ensure!(
        serve || monitor || args.is_empty(),
        "未知参数，请使用 --help"
    );
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .context("无法启动异步运行时")?;
    let server = if monitor {
        let directory = std::env::var_os("HONGGUO_MONITOR_DATA_DIR")
            .map(std::path::PathBuf::from)
            .unwrap_or_else(|| data_dir.join("monitor"));
        runtime.block_on(server::start_monitor(
            &directory,
            server::MonitorConfig::from_env()?,
        ))?
    } else {
        runtime.block_on(server::start(&data_dir))?
    };
    if serve || monitor {
        println!("{}", server.url);
        runtime.block_on(async {
            wait_for_shutdown().await?;
            server.shutdown().await;
            Ok::<_, anyhow::Error>(())
        })?;
    } else {
        desktop(runtime, server)?;
    }
    Ok(())
}

async fn wait_for_shutdown() -> Result<()> {
    #[cfg(unix)]
    {
        let mut terminate =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())?;
        tokio::select! {
            result = tokio::signal::ctrl_c() => result.context("等待退出信号失败"),
            _ = terminate.recv() => Ok(()),
        }
    }
    #[cfg(not(unix))]
    {
        tokio::signal::ctrl_c().await.context("等待退出信号失败")
    }
}

#[cfg(all(feature = "desktop", any(target_os = "windows", target_os = "macos")))]
fn desktop(runtime: tokio::runtime::Runtime, server: server::RunningServer) -> Result<()> {
    use tao::{
        dpi::LogicalSize,
        event::{Event, WindowEvent},
        event_loop::{ControlFlow, EventLoop},
        window::{Theme, WindowBuilder},
    };
    use wry::{NewWindowResponse, WebViewBuilder};

    let event_loop = EventLoop::new();
    let window = WindowBuilder::new()
        .with_title("hongguoTV")
        .with_theme(Some(Theme::Dark))
        .with_background_color((17, 19, 23, 255))
        .with_inner_size(LogicalSize::new(1180.0, 800.0))
        .with_min_inner_size(LogicalSize::new(700.0, 525.0))
        .build(&event_loop)
        .context("无法创建红果窗口")?;
    let scope = server
        .url
        .strip_suffix("index.html")
        .unwrap_or(&server.url)
        .to_owned();
    let downloads = scope.clone();
    let webview = WebViewBuilder::new()
        .with_background_color((17, 19, 23, 255))
        .with_url(&server.url)
        .with_navigation_handler(move |url| url.starts_with(&scope))
        .with_new_window_req_handler(move |url, _| {
            if hongguo_desktop::catalog::is_official_player_url(&url)
                || hongguo_desktop::updates::is_project_url(&url)
                || hongguo_desktop::updates::is_local_download(&url, &downloads)
            {
                std::thread::spawn(move || open_external(&url));
            }
            NewWindowResponse::Deny
        })
        .build(&window)
        .context("无法启动系统 WebView")?;
    event_loop.run(move |event, _, flow| {
        let _keep_alive = (&runtime, &server, &window, &webview);
        *flow = ControlFlow::Wait;
        if let Event::WindowEvent {
            event: WindowEvent::CloseRequested,
            ..
        } = event
        {
            *flow = ControlFlow::Exit;
        }
    })
}

#[cfg(all(feature = "desktop", any(target_os = "macos", target_os = "windows")))]
fn open_external(url: &str) {
    #[cfg(target_os = "macos")]
    let command = "/usr/bin/open";
    #[cfg(target_os = "windows")]
    let command = "explorer.exe";
    if std::process::Command::new(command)
        .arg(url)
        .status()
        .is_err()
    {
        eprintln!("无法打开外部页面");
    }
}

#[cfg(not(all(feature = "desktop", any(target_os = "windows", target_os = "macos"))))]
fn desktop(_runtime: tokio::runtime::Runtime, _server: server::RunningServer) -> Result<()> {
    anyhow::bail!("当前构建仅支持 --serve 或 --monitor，桌面窗口需要 macOS 或 Windows")
}
