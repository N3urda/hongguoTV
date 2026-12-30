// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// Android 应用更新流程：检查版本、下载 APK，并通过系统安装器请求安装。

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import com.hongguotv.core.AppUpdate
import com.hongguotv.core.AppUpdateRepository
import com.hongguotv.core.AppUpdateRoute
import com.hongguotv.core.AppUpdateSource
import com.hongguotv.core.NativePlaybackProvider
import com.hongguotv.core.UpdateFiles
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Foreground-only updater: no background service, and no networking or prompts during playback. */
class AppUpdater(
    private val activity: Activity,
    repository: AppUpdateSource? = null,
    private val idle: () -> Boolean,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val preferences = activity.getSharedPreferences("app_updates", Activity.MODE_PRIVATE)
    private val repository = repository ?: AppUpdateRepository(Build.VERSION.SDK_INT) { updateRoute }
    private val apk = File(activity.cacheDir, "updates/update.apk")
    private var task: Future<*>? = null
    private var generation = 0
    private var active = false
    private var busy = false
    private var available: AppUpdate? = null
    private var ready = false
    private var permissionRequested = false
    private var permissionInstallSession = false
    private var permissionLegacyFile = false
    private var exportPending = false
    private var optionsDialog: AlertDialog? = null
    private var dialog: AlertDialog? = null
    val showing
        get() = dialog?.isShowing == true || optionsDialog?.isShowing == true

    private var statusView: TextView? = null
    private var anchor: View? = null
    private var status = "当前版本 ${BuildConfig.VERSION_NAME}"
    private var retryAfter = 0L
    private val auto
        get() = preferences.getBoolean("automatic", !BuildConfig.DEBUG)

    internal var updateRoute: AppUpdateRoute
        get() = AppUpdateRoute.fromPreference(preferences.all["route"] as? String)
        set(value) {
            if (value == updateRoute) return
            interrupt()
            preferences.edit().putString("route", value.name).remove("last_attempt").apply()
            available = null
            ready = false
            retryAfter = 0L
            updateStatus("已切换至 ${value.label}，可重新检查更新")
            renderActions()
        }

    private val poll =
        object : Runnable {
            override fun run() {
                if (!active) return
                if (idle() && dialog == null && !busy && auto) {
                    val now = System.currentTimeMillis()
                    val last = preferences.getLong("last_attempt", 0)
                    val lastProvider = preferences.getLong("last_provider_attempt", 0)
                    val feed = NativePlaybackProvider.feed()
                    val update = available
                    when {
                        update != null && !ready && now >= retryAfter -> download()
                        feed != null && (now < lastProvider || now - lastProvider >= CHECK_INTERVAL_MS) ->
                            work({ stageProvider(feed) }) { revision ->
                                if (revision > 0 && available == null)
                                    updateStatus("已下载取流更新 $revision，下一次取流生效")
                            }
                        !ready && (now < last || now - last >= CHECK_INTERVAL_MS) -> check(manual = false)
                    }
                }
                main.postDelayed(this, 15000)
            }
        }

    fun resume() {
        active = true
        main.removeCallbacks(poll)
        main.postDelayed(poll, 8000)
        val sessionState = activity.getSharedPreferences("update_install_session", 0)
        sessionState.getString("result_text", null)?.let {
            sessionState.edit().remove("result_text").apply()
            updateStatus(it)
        }
        if (exportPending) {
            exportPending = false
            saveApk()
        } else if (available == null && !busy) {
            restoreDownload()
        }
        if (permissionRequested) {
            permissionRequested = false
            if (Build.VERSION.SDK_INT < 26 || activity.packageManager.canRequestPackageInstalls())
                install(permissionInstallSession, permissionLegacyFile)
            else {
                status = "安装权限未开启，可在这里再次安装"
                show(anchor)
            }
        }
    }

    fun pause() {
        active = false
        main.removeCallbacks(poll)
        interrupt()
        dialog?.dismiss()
        optionsDialog?.dismiss()
        rules.dismiss()
    }

    fun interrupt() {
        generation++
        task?.cancel(true)
        task = null
        repository.cancel()
        busy = false
    }

    fun destroy() {
        pause()
        worker.shutdownNow()
        // TLS socket close may send close_notify; it must not run on Android's main thread.
        Thread({ repository.close() }, "hongguotv-update-cleanup").start()
    }

    private var ruleView: TextView? = null

    private val rules = RuleManager(activity, preferences, ::changeRule)

    private fun changeRule(revision: Long?) {
        if (!active || busy || !idle()) {
            updateStatus("请等待当前任务结束后重试")
            return
        }
        updateStatus(if (revision == null) "正在检查取流规则…" else "正在切换规则…")
        work({
            if (revision == null) {
                val feed = NativePlaybackProvider.feed() ?: throw IOException("当前构建未启用规则更新")
                val staged = stageProvider(feed)
                if (staged > 0) "已安装规则 $staged，下次取流生效" else "没有更高版本的规则"
            } else {
                val result = when {
                    !NativePlaybackProvider.select(revision) -> "切换失败，请检查备份是否有效及存储空间"
                    revision < 0 -> "已恢复自动选择规则"
                    revision == 0L -> "已固定使用内置规则"
                    else -> "已回滚并固定到 $revision"
                }
                rules.record(result)
                result
            }
        }) { result ->
            updateStatus(result)
            refreshRuleVersion()
        }
    }

    private fun refreshRuleVersion(manage: Boolean = false) {
        val view = ruleView ?: return
        worker.execute {
            val state = runCatching { NativePlaybackProvider.status() }.getOrNull()
            main.post {
                if (view !== ruleView || !active) return@post
                if (state == null) view.text = "取流规则状态不可用"
                else {
                    val revision = state.active.takeIf { it > 0 }?.toString() ?: "内置版本"
                    view.text = "取流规则  ·  $revision（自动线路）" + if (state.selected != null) " · 已固定" else ""
                    if (manage && dialog?.isShowing == true) rules.show(state)
                }
            }
        }
    }

    private fun updateStatus(text: String) {
        status = text
        statusView?.text = text
    }

    private fun renderActions() {
        dialog?.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
            visibility = if (ready) View.VISIBLE else View.GONE
            isEnabled = !busy
        }
        dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            text =
                when {
                    busy -> "处理中…"
                    ready -> "安装新版"
                    available != null -> "下载新版"
                    else -> "检查更新"
                }
            // Keep D-pad focus stable while the request runs; action methods reject duplicates.
            isEnabled = true
        }
    }

    fun show(from: View?) {
        if (!active) return
        anchor = from
        dialog?.dismiss()
        val dp = activity.resources.displayMetrics.density
        val body =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), 0)
            }
        statusView =
            TextView(activity).apply {
                text = status
                textSize = 17f
                setTextColor(TvStyle.text)
            }
        body.addView(statusView)
        ruleView = TextView(activity).apply {
            text = "正在读取取流规则…"
            textSize = 15f
            setTextColor(TvStyle.muted)
        }
        body.addView(ruleView)
        body.addView(android.widget.Button(activity).apply {
            text = "规则管理与回滚"
            setOnClickListener { refreshRuleVersion(manage = true) }
        })
        refreshRuleVersion()
        body.addView(
            CheckBox(activity).apply {
                text = "自动检查并下载更新"
                setTextColor(TvStyle.text)
                buttonTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(TvStyle.accent, TvStyle.outline),
                )
                isChecked = auto
                setOnCheckedChangeListener { _, enabled ->
                    preferences.edit().putBoolean("automatic", enabled).apply()
                    if (!enabled && busy) {
                        interrupt()
                        updateStatus("自动更新已关闭，可手动检查")
                        renderActions()
                    }
                }
            }
        )
        body.addView(
            TextView(activity).apply {
                text = "后台检查与下载不会弹窗或打断浏览。请在此处主动安装新版，收藏与观看记录保留。"
                textSize = 13f
                setTextColor(TvStyle.muted)
                setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
            }
        )
        val next =
            AlertDialog.Builder(activity)
                .setTitle("版本与更新 · ${BuildConfig.VERSION_NAME}")
                .setView(ScrollView(activity).apply { addView(body) })
                .setNegativeButton("稍后", null)
                .setNeutralButton("安装方式 / 保存", null)
                .setPositiveButton("检查更新", null)
                .create()
        dialog = next
        next.setOnDismissListener {
            if (dialog === next) {
                dialog = null
                statusView = null
                rules.dismiss()
                ruleView = null
            }
            if (from?.isAttachedToWindow == true) from.requestFocus()
        }
        next.show()
        TvVisual.styleAlertDialog(next)
        next.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            when {
                ready -> install()
                available != null -> download()
                else -> check()
            }
        }
        next.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { showInstallOptions() }
        next.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            next.dismiss()
        }
        renderActions()
        next.getButton(AlertDialog.BUTTON_POSITIVE).post {
            if (dialog === next) next.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus()
        }
    }

    private fun <T> work(action: () -> T, done: (T) -> Unit) {
        busy = true
        renderActions()
        val ticket = ++generation
        task =
            worker.submit {
                try {
                    val result = action()
                    main.post {
                        if (active && generation == ticket) {
                            busy = false
                            done(result)
                            renderActions()
                        }
                    }
                } catch (e: Exception) {
                    main.post {
                        if (active && generation == ticket) {
                            busy = false
                            ready = false
                            retryAfter = System.currentTimeMillis() + 30 * 60 * 1000L
                            updateStatus(
                                if (e is IOException) e.message ?: "更新失败，请重试" else "更新校验失败，请重试"
                            )
                            renderActions()
                        }
                    }
                }
            }
    }

    private fun stageProvider(feed: String): Long {
        preferences.edit().putLong("last_provider_attempt", System.currentTimeMillis()).apply()
        if (NativePlaybackProvider.status()?.selected != null) return 0
        return try {
            val result = repository.installProvider(feed) { packageBytes ->
                if (Thread.currentThread().isInterrupted) throw IOException("规则更新已取消")
                NativePlaybackProvider.stage(packageBytes)
            }
            rules.record(if (result > 0) "安装规则 $result" else "未发现更高版本")
            main.post { refreshRuleVersion() }
            result
        } catch (e: Exception) {
            if (!Thread.currentThread().isInterrupted) rules.record(when {
                e is java.net.SocketTimeoutException -> "规则下载超时"
                e.message?.contains("校验失败") == true -> "规则签名或版本校验失败"
                else -> "规则下载或安装失败"
            })
            throw e
        }
    }

    private fun check(manual: Boolean = true) {
        if (busy || !active || !idle()) return
        preferences.edit().putLong("last_attempt", System.currentTimeMillis()).apply()
        updateStatus("正在检查新版…")
        work({
            val ruleResult = runCatching {
                if (manual) NativePlaybackProvider.feed()?.let(::stageProvider) ?: 0 else 0
            }
            repository.latest() to ruleResult
        }) { (update, ruleResult) ->
            val staged = ruleResult.getOrDefault(0L)
            val ruleFailure = ruleResult.exceptionOrNull()?.let { "播放规则检查未完成，现有规则继续可用" }
            available =
                update.takeIf {
                    it.newerThan(BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT)
                }
            ready = false
            if (available == null) {
                updateStatus(
                    if (
                        update.versionCode > BuildConfig.VERSION_CODE &&
                            update.minSdk > Build.VERSION.SDK_INT
                    )
                        "新版需要 Android API ${update.minSdk}，当前电视继续使用本版"
                    else if (ruleFailure != null) "应用已是最新版本 ${BuildConfig.VERSION_NAME}；$ruleFailure"
                    else if (staged > 0) "已下载取流更新 $staged，下一次取流生效"
                    else "已是最新版本 ${BuildConfig.VERSION_NAME}"
                )
                preferences.edit().remove("downloaded_update").apply()
                worker.execute { apk.delete() }
            } else {
                updateStatus(
                    "发现 ${update.versionName} · ${"%.1f".format(update.size/1048576.0)} MB\n${update.notes}" +
                        (ruleFailure?.let { "\n$it" } ?: "")
                )
                if (auto || dialog != null) download()
            }
        }
    }

    private fun download() {
        val update = available ?: return
        if (busy || !active || !idle()) return
        updateStatus("正在下载 ${update.versionName}…")
        val ticket = generation + 1
        work({
            repository.download(update, apk) { percent ->
                main.post {
                    if (generation == ticket && active)
                        updateStatus("正在下载 ${update.versionName} · $percent%")
                }
            }
            validateApk(update)
        }) {
            ready = true
            preferences.edit().putString("downloaded_update", cachedUpdate(update)).apply()
            updateStatus("${update.versionName} 已下载并校验\n${update.notes}\n\n确认后由系统覆盖安装，保留本机记录。")
        }
    }

    @Suppress("DEPRECATION")
    private fun validateApk(update: AppUpdate) {
        if (!UpdateFiles.verify(apk, update)) throw IOException("安装包校验未通过，请重新下载")
        val pm = activity.packageManager
        val flags = UpdateApkSignatures.flags()
        val candidate = pm.getPackageArchiveInfo(apk.path, flags) ?: throw IOException("安装包无法识别")
        val installed = pm.getPackageInfo(activity.packageName, flags)
        val version =
            if (Build.VERSION.SDK_INT >= 28) candidate.longVersionCode
            else candidate.versionCode.toLong()
        // ApplicationInfo.minSdkVersion is unavailable on API 23. The system installer
        // still enforces the APK's declared minimum there; retain all hash/signature checks.
        if (
            candidate.packageName != activity.packageName ||
                version != update.versionCode ||
                candidate.versionName != update.versionName ||
                version <= BuildConfig.VERSION_CODE ||
                (Build.VERSION.SDK_INT >= 24 &&
                    candidate.applicationInfo?.minSdkVersion != update.minSdk)
        )
            throw IOException("新版包名或版本不匹配，已阻止安装")
        UpdateApkSignatures.verify(installed, candidate)
    }

    private var legacyApk: File? = null
    private var installerFailure = ""

    /** 仅 Android 6 准备旧式入口；外部目录不可用时仍保留内容授权入口。 */
    private fun prepareLegacyApk(update: AppUpdate) {
        legacyApk = null
        if (Build.VERSION.SDK_INT >= 24) return
        legacyApk = runCatching {
            val directory = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: throw IOException("外部目录不可用")
            stageLegacyApk(apk, directory) { UpdateFiles.verify(it, update) }
        }.onFailure {
            android.util.Log.w("HongguoTV", "Legacy update copy failed: ${installerError(it)}")
        }.getOrNull()
    }

    /** 依次尝试安装入口；查询结果不能作为是否允许启动的依据。 */
    private fun launchInstaller(uri: Uri): Boolean {
        val fileUri = if (Build.VERSION.SDK_INT < 24) legacyApk?.let(Uri::fromFile) else null
        val sources = installerIntents(uri, fileUri?.takeIf { it != uri })
        val failures = mutableMapOf<String, Int>()
        sources.forEachIndexed { index, candidate ->
            candidate.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            candidate.clipData = ClipData.newRawUri("更新安装包", uri)
            val result = runCatching { activity.startActivity(candidate) }
            if (result.isSuccess) return true
            val reason = installerError(result.exceptionOrNull()!!)
            failures[reason] = (failures[reason] ?: 0) + 1
            // 只记录入口序号、传递方式和异常类别，不输出文件地址或异常正文。
            android.util.Log.w("HongguoTV", "Update installer entry=${index + 1} scheme=${candidate.data?.scheme} failure=$reason")
        }
        installerFailure = "已尝试 ${sources.size} 个入口：" +
            failures.entries.joinToString("，") { "${it.key} ${it.value}" }
        return false
    }

    companion object {
        internal const val EXPORT_PERMISSION = 947

        internal fun cachedUpdate(update: AppUpdate): String = org.json.JSONObject().apply {
            put("schema", 1)
            put("packageName", "com.hongguotv.nativeapp")
            put("versionCode", update.versionCode)
            put("versionName", update.versionName)
            put("minSdk", update.minSdk)
            put("tag", update.tag)
            put("notes", update.notes)
            put("apk", org.json.JSONObject().put("name", update.fileName)
                .put("size", update.size).put("sha256", update.sha256))
        }.toString()

        private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
        /** 常见电视/手机安装器的组件名；隐式匹配失败时按组件直达。 */
        private val INSTALLER_COMPONENTS =
            listOf(
                // Android 7+ 的公开入口是 InstallStart，PackageInstallerActivity 多为内部页面，
                // 只在少数厂商 ROM 上可直接拉起，放在后面兜底。
                "com.android.packageinstaller" to "com.android.packageinstaller.InstallStart",
                "com.google.android.packageinstaller" to "com.android.packageinstaller.InstallStart",
                "com.miui.packageinstaller" to "com.miui.packageinstaller.PackageInstallerActivity",
                "com.android.packageinstaller" to "com.android.packageinstaller.PackageInstallerActivity",
                "com.google.android.packageinstaller" to "com.android.packageinstaller.PackageInstallerActivity",
            )

        /** 先尝试内容授权入口，再尝试 Android 6 外部副本的旧式文件入口。 */
        internal fun installerIntents(uri: Uri, fileUri: Uri?): List<Intent> {
            val type = "application/vnd.android.package-archive"
            val sources = mutableListOf<Intent>()
            val uris = listOfNotNull(uri, fileUri?.takeIf { Build.VERSION.SDK_INT < 24 })
            for (source in uris) {
                if (Build.VERSION.SDK_INT < 26)
                    sources += Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(source, type)
                sources += Intent(Intent.ACTION_VIEW).setDataAndType(source, type)
                for ((pkg, cls) in INSTALLER_COMPONENTS) {
                    sources += Intent(Intent.ACTION_VIEW).setClassName(pkg, cls).setDataAndType(source, type)
                    if (Build.VERSION.SDK_INT < 26)
                        sources += Intent(Intent.ACTION_INSTALL_PACKAGE).setClassName(pkg, cls).setDataAndType(source, type)
                }
            }
            return sources
        }

        /** 不放宽私有目录权限；复制完成并校验后才暴露旧式文件路径。 */
        internal fun stageLegacyApk(source: File, directory: File, verify: (File) -> Boolean): File {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法准备外部安装目录")
            val target = File(directory, "guoying-tv-update.apk")
            val temporary = File(directory, "guoying-tv-update.apk.part")
            try {
                source.inputStream().use { input -> temporary.outputStream().use { input.copyTo(it) } }
                if (!verify(temporary)) throw IOException("外部安装副本校验失败")
                if (!temporary.renameTo(target)) throw IOException("无法保存外部安装副本")
                return target
            } finally {
                temporary.delete()
            }
        }

        internal fun installerError(error: Throwable): String = when (error) {
            is android.content.ActivityNotFoundException -> "入口不存在"
            is SecurityException -> "系统拒绝"
            else -> "调用失败"
        }
    }

    private fun restoreDownload() {
        val cached = preferences.getString("downloaded_update", null) ?: return
        work({
            runCatching {
                val update = AppUpdate.parse(cached, Build.VERSION.SDK_INT)
                check(update.newerThan(BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT))
                validateApk(update)
                update
            }.getOrNull()
        }) { update ->
            if (update == null) preferences.edit().remove("downloaded_update").apply()
            else {
                available = update
                ready = true
                updateStatus("${update.versionName} 已下载并校验，可安装或保存安装包。")
            }
        }
    }

    private fun showInstallOptions() {
        if (busy || !active || !ready) return
        val labels = mutableListOf("系统兼容安装", "常规安装", "保存安装包到下载目录")
        if (Build.VERSION.SDK_INT < 24) labels.add("旧版文件安装")
        val items = object : android.widget.ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1, labels) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply { setTextColor(TvStyle.text) }
        }
        val next = AlertDialog.Builder(activity).setTitle("安装方式 / 保存安装包")
            .setAdapter(items) { _, index ->
                when (index) {
                    0 -> install(useSession = true)
                    1 -> install(useSession = false)
                    2 -> saveApk()
                    3 -> install(useSession = false, legacyFile = true)
                }
            }.setNegativeButton("返回", null).create()
        optionsDialog = next
        next.setOnDismissListener { if (optionsDialog === next) optionsDialog = null }
        next.show()
        TvVisual.styleAlertDialog(next)
    }

    internal fun onStoragePermissionResult(requestCode: Int, results: IntArray) {
        if (requestCode != EXPORT_PERMISSION) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (active) saveApk() else exportPending = true
        } else updateStatus("未获得存储权限，安装包仍保留，可继续安装或再次保存。")
    }

    private fun saveApk() {
        val update = available ?: return
        if (busy || !active || !ready) return
        if (Build.VERSION.SDK_INT in 23..28 && activity.checkSelfPermission(
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), EXPORT_PERMISSION)
            return
        }
        updateStatus("正在保存安装包…")
        work({
            validateApk(update)
            runCatching { UpdateApkExport.save(activity, apk, update) }
        }) { result ->
            updateStatus(result.fold(
                { "安装包已保存：$it\n可用系统文件管理器打开并覆盖安装，无需卸载旧版。" },
                { "无法保存到下载目录，请检查存储权限和剩余空间；安装包仍可在这里安装。" },
            ))
        }
    }

    private fun install(useSession: Boolean = Build.VERSION.SDK_INT < 24, legacyFile: Boolean = false) {
        val update = available ?: return
        if (busy || !active || !ready) return
        work({
            validateApk(update)
            prepareLegacyApk(update)
        }) {
            try {
                if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
                    val opened = runCatching {
                        activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${activity.packageName}")))
                    }.isSuccess
                    if (opened) {
                        permissionRequested = true
                        permissionInstallSession = useSession
                        permissionLegacyFile = legacyFile
                        updateStatus("已打开安装权限设置，允许后返回这里再次点安装新版")
                        return@work
                    }
                }
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
                if (useSession) submitSession(uri)
                else if (legacyFile) {
                    val file = legacyApk
                    if (file == null || !launchInstaller(Uri.fromFile(file)))
                        updateStatus("旧版文件安装不可用，可选择系统兼容安装或保存安装包。")
                } else if (!launchInstaller(uri)) submitSession(uri)
                else updateStatus("已打开系统安装器。如未安装成功，可返回「安装方式 / 保存」切换方式或保存 APK。")
            } catch (error: Exception) {
                permissionRequested = false
                android.util.Log.w("HongguoTV", "Update installer setup failed: ${installerError(error)}")
                updateStatus("安装入口准备失败，可选择其他安装方式或保存安装包。")
            }
        }
    }

    private fun submitSession(uri: Uri) {
        updateStatus("正在准备系统兼容安装…")
        work({ runCatching { UpdateInstallSession.submit(activity, apk) } }) { result ->
            if (result.isSuccess) updateStatus("已提交系统安装会话，请在系统确认页继续安装。未成功时可返回切换安装方式或保存 APK。")
            else if (launchInstaller(uri)) updateStatus("已打开常规安装器。未成功时可返回保存安装包。")
            else updateStatus("无法打开系统安装器（$installerFailure），请保存安装包后用文件管理器安装。")
        }
    }
}
