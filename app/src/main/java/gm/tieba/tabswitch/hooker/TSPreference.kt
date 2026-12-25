package gm.tieba.tabswitch.hooker

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.RelativeLayout
import android.widget.ScrollView
import gm.tieba.tabswitch.bridge.XposedBridge
import gm.tieba.tabswitch.BuildConfig
import gm.tieba.tabswitch.Constants.strings
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.Preferences.getAll
import gm.tieba.tabswitch.dao.Preferences.getBoolean
import gm.tieba.tabswitch.dao.Preferences.getString
import gm.tieba.tabswitch.dao.Preferences.getIsAutoSignEnabled
import gm.tieba.tabswitch.dao.Preferences.getIsEULAAccepted
import gm.tieba.tabswitch.dao.Preferences.putAutoSignEnabled
import gm.tieba.tabswitch.dao.Preferences.putBoolean
import gm.tieba.tabswitch.dao.Preferences.putString
import gm.tieba.tabswitch.dao.Preferences.putEULAAccepted
import gm.tieba.tabswitch.dao.SettingsBackup
import gm.tieba.tabswitch.dao.CollectionSnapshotCodec
import gm.tieba.tabswitch.hooker.TSPreferenceHelper.PreferenceLayout
import gm.tieba.tabswitch.hooker.TSPreferenceHelper.SwitchButtonHolder
import gm.tieba.tabswitch.dao.ThreadSnapshotStore
import gm.tieba.tabswitch.hooker.TSPreferenceHelper.createButton
import gm.tieba.tabswitch.hooker.add.CustomFontSize
import gm.tieba.tabswitch.hooker.add.validImportedSnapshot
import gm.tieba.tabswitch.hooker.deobfuscation.DeobfuscationHelper.getTbVersion
import gm.tieba.tabswitch.hooker.deobfuscation.Matcher
import gm.tieba.tabswitch.hooker.eliminate.CommentToolbar
import gm.tieba.tabswitch.hooker.eliminate.HomeTopTab
import gm.tieba.tabswitch.util.Logger
import gm.tieba.tabswitch.util.dipToPx
import gm.tieba.tabswitch.util.getColor
import gm.tieba.tabswitch.util.getObjectField
import gm.tieba.tabswitch.hooker.extra.LowSpecMode
import gm.tieba.tabswitch.logBoth
import gm.tieba.tabswitch.util.fixAlertDialogWidth
import gm.tieba.tabswitch.util.getDialogTheme
import gm.tieba.tabswitch.widget.NavigationBar
import gm.tieba.tabswitch.widget.TbToast
import gm.tieba.tabswitch.widget.TbToast.Companion.showTbToast
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class TSPreference : XposedContext(), IHooker, Obfuscated {

    override fun key(): String {
        return "ts_pref"
    }

    override fun matchers(): List<Matcher> {
        // 22.11 移除了 SecretSettingActivity，设置页改为劫持 ForbiddenForumActivity + 自建布局，不再依赖 DexKit 规则
        return emptyList()
    }

    override fun hook() {
        hookBeforeMethod(
            Dialog::class.java,
            "dismissDialog"
        ) { param ->
            val dialog = param.thisObject as? Dialog
            dialog?.takeIf { it.isShowing }?.window?.currentFocus?.let { view ->
                val imm = view.context.getSystemService(Activity.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(view.rootView.windowToken, 0)
            }
        }

        hookAfterMethod(
            "com.baidu.tieba.setting.more.MoreActivity",
            "onCreate", Bundle::class.java
        ) { param ->
            val activity = param.thisObject as Activity
            Logger.log("MoreActivity.onCreate hooked, injecting entry")
            try {
                val contentView = activity.findViewById<ViewGroup>(android.R.id.content)
                val parent = contentView.getChildAt(0) as RelativeLayout
                val scroll = parent.getChildAt(0) as ScrollView
                val containerView = scroll.getChildAt(0) as LinearLayout
                Logger.log("MoreActivity view chain ok, children=${containerView.childCount}")
                // 硬编码下标 11 在子视图不足时 IndexOutOfBounds: 收敛到容器末尾
                containerView.addView(
                    createButton(MAIN, null, true) { startRootPreferenceActivity(activity) },
                    minOf(11, containerView.childCount)
                )
                Logger.log("TS entry added")
            } catch (tr: Throwable) {
                Logger.log("inject entry FAILED")
                Logger.log(tr)
            }
        }

        hookAfterMethod(
            PROXY_ACTIVITY,
            "onCreate", Bundle::class.java
        ) { param ->
            val activity = param.thisObject as Activity
            val proxyPage0 = activity.intent.getStringExtra("proxyPage") ?: return@hookAfterMethod
            try {
                val navigationBar = NavigationBar(activity)
                installProxyContent(activity)
                when (proxyPage0) {
                    MAIN -> proxyPage(activity, navigationBar, MAIN, createRootPreference(activity))
                    BLOCK_MENU -> proxyPage(activity, navigationBar, BLOCK_MENU, createBlockMenuPreference(activity))
                    SIMPLIFY_MENU -> proxyPage(activity, navigationBar, SIMPLIFY_MENU, createSimplifyMenuPreference(activity))
                    EXTEND_MENU -> proxyPage(activity, navigationBar, EXTEND_MENU, createExtendMenuPreference(activity))
                }

            } catch (tr: Throwable) {
                val messages = ArrayList<String?>().apply {
                    add(strings["exception_init_preference"])
                    add(
                        "贴吧版本：%s, 模块版本：%d".format(Locale.CHINA, getTbVersion(getContext()), BuildConfig.VERSION_CODE)
                    )
                    add(Log.getStackTraceString(tr))
                }

                val message = TextUtils.join("\n", messages)
                logBoth(message)

                val alert = AlertDialog.Builder(
                    activity,
                    getDialogTheme(getContext())
                )
                    .setTitle("规则异常")
                    .setMessage(message)
                    .setCancelable(false)
                    .setPositiveButton(activity.getString(android.R.string.ok)) { _, _ -> activity.finish() }
                    .create()

                alert.show()
                fixAlertDialogWidth(alert)
            }
        }

        // SAF 选择器结果回调(日志目录/设置导出/设置恢复): 沿继承链找到声明
        // onActivityResult 的类再 hook
        var cls: Class<*>? = findClass(PROXY_ACTIVITY)
        while (cls != null && cls != Any::class.java) {
            val method = try {
                cls.getDeclaredMethod(
                    "onActivityResult",
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java
                )
            } catch (ignored: NoSuchMethodException) {
                null
            }
            if (method != null) {
                hookAfterMethod(method) { param ->
                    // 继承链可能最终挂到基类 onActivityResult(对宿主全部 Activity 生效):
                    // 限定目标类, 避免其他 Activity 以相同 requestCode 收结果时错误消费回调
                    val owner = param.thisObject as? Activity ?: return@hookAfterMethod
                    if (owner.javaClass.name != PROXY_ACTIVITY) return@hookAfterMethod
                    val requestCode = param.args[0] as? Int ?: return@hookAfterMethod
                    try {
                        sResultHandlers.dispatch(owner, requestCode, param.args[1] as? Int, param.args[2] as? Intent)
                    } catch (tr: Throwable) {
                        Logger.log("处理文件选择结果失败")
                        Logger.log(tr)
                    }
                }
                break
            }
            cls = cls.superclass
        }

        // sResultHandlers 按请求码强持有注册的回调(闭包引用 activity 等):
        // SAF 选择器不返回时(异常/进程切换) onActivityResult 不会触发, 必须在
        // 页面销毁时清空, 否则泄漏 Activity
        var destroyCls: Class<*>? = findClass(PROXY_ACTIVITY)
        while (destroyCls != null && destroyCls != Any::class.java) {
            val destroyMethod = try {
                destroyCls.getDeclaredMethod("onDestroy")
            } catch (ignored: NoSuchMethodException) {
                null
            }
            if (destroyMethod != null) {
                hookAfterMethod(destroyMethod) { param ->
                    // 沿继承链可能最终挂到 android.app.Activity.onDestroy, 限定目标类
                    val owner = param.thisObject as? Activity ?: return@hookAfterMethod
                    if (owner.javaClass.name == PROXY_ACTIVITY) sResultHandlers.clear(owner)
                }
                break
            }
            destroyCls = destroyCls.superclass
        }
    }

    private fun installProxyContent(activity: Activity) {
        val navigationBarView = getObjectField(activity, "com.baidu.tbadk.core.view.NavigationBar") as View
        (navigationBarView.parent as? ViewGroup)?.removeView(navigationBarView)
        val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            addView(
                container,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                navigationBarView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        activity.setContentView(root)
    }

    private fun proxyPage(activity: Activity, navigationBar: NavigationBar, title: String, preferenceLayout: LinearLayout) {
        navigationBar.apply {
            setTitleText(title)
            setCenterTextTitle("")
        }

        val contentView = activity.findViewById<ViewGroup>(android.R.id.content)
        val parent = contentView.getChildAt(0) as LinearLayout
        val mainScroll = parent.getChildAt(1) as ScrollView
        val containerView = mainScroll.getChildAt(0) as LinearLayout

        containerView.apply {
            removeAllViews()
            addView(preferenceLayout)
        }
    }

    // 行内文字入口: 在行 LinearLayout 的标题区(首个子项)右侧追加可点击文字按钮。
    // 布局依据(宿主 TbSettingTextTipView, aapt2 dump 22.13 r/NTp): 根 FrameLayout
    // 内的行 LinearLayout 首个子项是 width=0dp/weight=1 的标题区(内含标题
    // TextView), tip/箭头/开关依次排在它后面。入口必须放进这个权重区——
    // 若直接加进行 LinearLayout, WRAP_CONTENT 按钮会压缩权重区的可用空间,
    // 开关的 0.16f 权重随之缩水, 实测开关被推出屏幕右缘
    // 行内嵌套可点击 View 会与整行 OnClickListener 竞争触摸: 内层 View 自身
    // 的点击监听优先消费, 恰好实现"点文字触发入口、点行内其它区域不误触"
    // (扩展功能行等带 press 反馈触摸监听的行不冲突: 行监听只改背景色不消费事件)
    // 返回值: 行内按钮 TextView 引用(点击回调里直接改 text 即可刷新文案),
    // 构建失败返回 null——调用方无需再按文本前缀遍历反查(反查范式 2026-12-17
    // 审查轮废除: 引用在创建处即可交出, 无需 diff 注释里"难以反查"的绕路)
    private fun addInlineRowButton(activity: Activity, row: ViewGroup, text: String, onClick: () -> Unit): android.widget.TextView? {
        return try {
            // 行 LinearLayout 的首个 child = weight=1 标题区(文本变化时宽度自适应)
            if (row.childCount < 1) return null
            val titleArea = row.getChildAt(0) as? ViewGroup ?: return null
            // 色名兜底: CAM_X0302(#4070FF)=宿主标准主题蓝, 深色模式经皮肤系统
            // 自动切换; 此前 CAM_X0195 宿主资源表不存在(NotFoundException 被外层
            // catch 吞掉导致按钮整体消失), CAM_X0108 实际是灰(#8f8e94)。
            // 解析失败再退回 tip 灰
            val btnColor = try {
                getColor("CAM_X0302")
            } catch (ignored: Throwable) {
                getColor("CAM_X0109")
            }
            val inlineButton = android.widget.TextView(activity).apply {
                this.text = text
                textSize = 13f
                setTextColor(btnColor)
                setPadding(0, 0, dipToPx(activity, 6f), 0)
                // 单行省略: 标题区宽度过窄时不再挤压, 交给父容器权重机制
                maxLines = 1
                // 文字右对齐+垂直居中: 按钮占据标题区全部剩余空间(width=0+weight=1),
                // 文字贴到权重区右缘 = 行内箭头/开关左侧, 即"标题与箭头之间的空白区"
                gravity = android.view.Gravity.RIGHT or android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener { _ ->
                    onClick()
                }
            }
            // 追加到标题区末尾(标题 TextView 与隐藏 ImageView 之后):
            // weight=1 吸收标题与箭头之间的全部剩余宽度
            titleArea.addView(inlineButton)
            inlineButton
        } catch (tr: Throwable) {
            // 入口构建失败只损失该入口, 不影响设置页其余内容
            Logger.log("行内入口[$text]构建失败: $tr")
            null
        }
    }

    // 行内按钮文案: 反映 origin_src_only_wifi 当前值(2026-12-17 审查轮收敛,
    // 与按钮构建共用此处单一来源)
    private fun wifiGateLabel(): String =
        "WiFi下生效：" + if (getBoolean("origin_src_only_wifi")) "开" else "关"

    // 调起系统文件管理器的目录选择器(SAF), 结果在 onActivityResult hook 中回调
    private fun launchLogDirPicker(activity: Activity, onPicked: (String) -> Unit) {
        sResultHandlers[activity, REQUEST_LOG_DIR] = { data ->
            val uri = data?.data
            if (uri == null) {
                showTbToast("未选择文件夹", TbToast.LENGTH_SHORT)
            } else {
                val dir = Logger.setLogDir(getContext(), uri)
                if (dir == null) {
                    showTbToast("日志文件夹初始化失败，请换一个文件夹重试", TbToast.LENGTH_LONG)
                } else {
                    onPicked(dir)
                }
            }
        }
        try {
            activity.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                    // 再次打开时定位到上次选择的目录
                    Logger.getLogTreeUri()?.let { putExtra("android.provider.extra.INITIAL_URI", it) }
                },
                REQUEST_LOG_DIR
            )
        } catch (tr: Throwable) {
            sResultHandlers.remove(activity, REQUEST_LOG_DIR)
            Logger.log("打开目录选择器失败")
            Logger.log(tr)
            showTbToast("无法打开文件管理器", TbToast.LENGTH_SHORT)
        }
    }

    // ===== TS 设置备份/恢复 =====
    // 与"运行日志"同一 SAF 交互模式: 导出走 ACTION_CREATE_DOCUMENT(用户选保存
    // 位置与文件名), 恢复走 ACTION_OPEN_DOCUMENT(用户选备份文件), 结果经
    // onActivityResult hook 按请求码派发。快照/写入全部在结果回调内进行,
    // 选择器覆盖屏幕期间设置不会变化, 回调时刻即导出/恢复时刻

    // 设置备份入口弹窗: 导出与恢复共用一个入口, 二选一后各自走 SAF 文件选择器
    private fun showBackupDialog(activity: Activity) {
        val alert = AlertDialog.Builder(activity, getDialogTheme(getContext()))
            .setTitle("TS设置导出/恢复")
            .setItems(arrayOf("导出设置到文件", "从文件恢复设置")) { _, which ->
                when (which) {
                    0 -> exportSettings(activity)
                    1 -> importSettings(activity)
                }
            }
            .setNegativeButton(activity.getString(android.R.string.cancel), null)
            .create()
        alert.show()
        fixAlertDialogWidth(alert)
    }

    private val backupExecutor = Executors.newSingleThreadExecutor { task -> Thread(task, "TiebaTS-Backup") }

    private fun <T> runBackup(
        activity: Activity,
        operation: String,
        work: () -> T,
        complete: (Activity, T) -> Unit
    ) {
        val owner = WeakReference(activity)
        backupExecutor.execute {
            val result = runCatching(work)
            result.exceptionOrNull()?.let { Logger.log(it) }
            runOnUiThread {
                val current = owner.get()?.takeUnless { it.isFinishing || it.isDestroyed } ?: return@runOnUiThread
                try {
                    complete(current, result.getOrThrow())
                } catch (failure: Throwable) {
                    if (result.isSuccess) Logger.log(failure)
                    showTbToast("${operation}失败: ${failure.message}", TbToast.LENGTH_SHORT)
                }
            }
        }
    }

    private fun exportSettings(activity: Activity) {
        sResultHandlers[activity, REQUEST_EXPORT_SETTINGS] = { data ->
            val uri = data?.data
            if (uri == null) {
                showTbToast("未选择文件", TbToast.LENGTH_SHORT)
            } else {
                runBackup(activity, "导出", {
                    val prefs = getAll()
                    val bytes = SettingsBackup.buildBackupBytes(prefs)
                    val stream = getContext().contentResolver.openOutputStream(uri, "wt")
                        ?: throw IOException("打开导出文件失败")
                    stream.use { it.write(bytes) }
                    prefs.keys.count { !SettingsBackup.isExcluded(it) }
                }) { _, count ->
                    Logger.log("设置已导出: $count 项")
                    showTbToast("已导出 $count 项设置", TbToast.LENGTH_SHORT)
                }
            }
        }
        try {
            activity.startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    // TS + 时间戳(到分钟): 多次导出天然不重名, 按名可辨先后
                    putExtra(Intent.EXTRA_TITLE, "TS_${backupFileStamp()}.json")
                },
                REQUEST_EXPORT_SETTINGS
            )
        } catch (tr: Throwable) {
            sResultHandlers.remove(activity, REQUEST_EXPORT_SETTINGS)
            Logger.log("打开文件选择器失败")
            Logger.log(tr)
            showTbToast("无法打开文件管理器", TbToast.LENGTH_SHORT)
        }
    }

    // 恢复: 选文件 → 解析校验 → 确认弹窗(展示备份元信息) → 整体替换偏好。
    // 只改 TS_preferences: hooker 的注册状态在启动时确定, 需重启贴吧才完整生效
    private fun importSettings(activity: Activity) {
        sResultHandlers[activity, REQUEST_IMPORT_SETTINGS] = { data ->
            val uri = data?.data
            if (uri == null) {
                showTbToast("未选择文件", TbToast.LENGTH_SHORT)
            } else {
                runBackup(activity, "读取设置", { readBackupFile(uri) }) { current, backup ->
                    showRestoreConfirmDialog(current, backup) {
                        runBackup(current, "恢复", { SettingsBackup.restore(backup.entries) }) { _, _ ->
                            Logger.log("设置恢复完成: ${backup.entries.size} 项, 重启贴吧后生效")
                            showTbToast("恢复成功(共 ${backup.entries.size} 项)，重启贴吧后生效", TbToast.LENGTH_LONG)
                        }
                    }
                }
            }
        }
        try {
            activity.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    // 文件提供器对 .json 的 MIME 上报不统一(application/octet-stream
                    // 常见), 不按 MIME 过滤, 内容合法性由解析校验兜住
                    type = "*/*"
                },
                REQUEST_IMPORT_SETTINGS
            )
        } catch (tr: Throwable) {
            sResultHandlers.remove(activity, REQUEST_IMPORT_SETTINGS)
            Logger.log("打开文件选择器失败")
            Logger.log(tr)
            showTbToast("无法打开文件管理器", TbToast.LENGTH_SHORT)
        }
    }

    // 有界读取: 按字节上限截断, 误选大文件时不整读进内存
    private fun readBackupFile(uri: Uri): SettingsBackup.BackupData {
        val stream = getContext().contentResolver.openInputStream(uri)
            ?: throw IOException("无法读取所选文件")
        stream.use { input ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = input.read(chunk)
                if (read <= 0) break
                total += read
                if (total > SettingsBackup.MAX_BACKUP_BYTES) {
                    throw IllegalArgumentException("文件过大，不是有效的设置备份")
                }
                buffer.write(chunk, 0, read)
            }
            return SettingsBackup.parseBackupBytes(buffer.toByteArray())
        }
    }

    private fun showRestoreConfirmDialog(
        activity: Activity,
        backup: SettingsBackup.BackupData,
        onConfirmed: () -> Unit
    ) {
        val message = buildString {
            append("备份时间：").append(backup.exportTime.ifEmpty { "未知" }).append('\n')
            append("备份模块版本：").append(backup.moduleVersion.ifEmpty { "未知" }).append('\n')
            append("设置项：").append(backup.entries.size).append(" 项\n\n")
            append("恢复将覆盖当前全部设置（运行日志目录等设备信息保留），恢复后需重启贴吧生效。")
        }
        val alert = AlertDialog.Builder(activity, getDialogTheme(getContext()))
            .setTitle("恢复设置")
            .setMessage(message)
            .setNegativeButton(activity.getString(android.R.string.cancel), null)
            .setPositiveButton(activity.getString(android.R.string.ok)) { _, _ -> onConfirmed() }
            .create()
        alert.show()
        fixAlertDialogWidth(alert)
    }

    // 备份文件名时间戳(到分钟): 同名文档由 SAF 自动加 "(1)" 后缀兜底
    private fun backupFileStamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmm", Locale.CHINA).format(Date())

    // ---------- 帖子收藏快照: 快照导出/恢复 ----------
    // 与"TS设置导出/恢复"同款 SAF 范式(请求码回调注册表 + onActivityResult hook
    // 派发), 数据编解码在 ThreadSnapshotStore/CollectionSnapshotCodec。
    // 恢复为合并语义: 文件里的快照并入当前库, 已存在 tid 跳过不覆盖。

    // 导出/恢复入口弹窗(帖子收藏快照行的行内按钮)
    private fun showSnapshotBackupDialog(activity: Activity) {
        val alert = AlertDialog.Builder(activity, getDialogTheme(getContext()))
            .setTitle("帖子收藏快照")
            .setItems(arrayOf("导出到文件", "从文件恢复(合并)")) { _, which ->
                when (which) {
                    0 -> exportSnapshot(activity)
                    1 -> importSnapshot(activity)
                }
            }
            .setNegativeButton(activity.getString(android.R.string.cancel), null)
            .create()
        alert.show()
        fixAlertDialogWidth(alert)
    }

    private fun exportSnapshot(activity: Activity) {
        runBackup(activity, "导出", ThreadSnapshotStore::count) { current, count ->
            if (count == 0) {
                showTbToast("暂无快照可导出", TbToast.LENGTH_SHORT)
            } else {
                chooseSnapshotDestination(current)
            }
        }
    }

    private fun chooseSnapshotDestination(activity: Activity) {
        sResultHandlers[activity, REQUEST_EXPORT_SNAPSHOT] = { data ->
            val uri = data?.data
            if (uri == null) {
                showTbToast("未选择文件", TbToast.LENGTH_SHORT)
            } else {
                runBackup(activity, "导出", {
                    val context = getContext()
                    val pending = File.createTempFile(".ts-snapshot-", ".tmp", context.cacheDir)
                    try {
                        val exported = pending.outputStream().use(ThreadSnapshotStore::exportAll)
                        pending.inputStream().use { input ->
                            val stream = context.contentResolver.openOutputStream(uri, "wt")
                                ?: throw IOException("打开导出文件失败")
                            stream.use { input.copyTo(it) }
                        }
                        exported
                    } finally {
                        pending.delete()
                    }
                }) { _, exported ->
                    Logger.log("快照已导出: $exported 条")
                    showTbToast("已导出 $exported 条快照", TbToast.LENGTH_SHORT)
                }
            }
        }
        try {
            activity.startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    // 收藏快照单帖可达 MB 级, 文件按名可辨内容与先后
                    putExtra(Intent.EXTRA_TITLE, "TS_CollectionSnapshot_${backupFileStamp()}.json")
                },
                REQUEST_EXPORT_SNAPSHOT
            )
        } catch (tr: Throwable) {
            sResultHandlers.remove(activity, REQUEST_EXPORT_SNAPSHOT)
            Logger.log("打开文件选择器失败")
            Logger.log(tr)
            showTbToast("无法打开文件管理器", TbToast.LENGTH_SHORT)
        }
    }

    private fun importSnapshot(activity: Activity) {
        if (!ThreadSnapshotStore.isReady()) {
            showTbToast("快照库未就绪，无法恢复", TbToast.LENGTH_SHORT)
            return
        }
        sResultHandlers[activity, REQUEST_IMPORT_SNAPSHOT] = { data ->
            val uri = data?.data
            if (uri == null) {
                showTbToast("未选择文件", TbToast.LENGTH_SHORT)
            } else {
                runBackup(activity, "读取快照", {
                    val stream = getContext().contentResolver.openInputStream(uri)
                        ?: throw IOException("无法读取所选文件")
                    stream.use { CollectionSnapshotCodec.readBackup(it, ::validImportedSnapshot) }
                }) { current, backup ->
                    showSnapshotRestoreConfirmDialog(current, backup.info) {
                        runBackup(current, "恢复", { ThreadSnapshotStore.importMerge(backup) }) { _, result ->
                            Logger.log("快照恢复完成: 合并 ${result.merged} 条, 跳过 ${result.skipped} 条, 失败 ${result.failed} 条")
                            showTbToast(
                                "已合并 ${result.merged} 条(跳过 ${result.skipped} 条, 失败 ${result.failed} 条)",
                                TbToast.LENGTH_LONG
                            )
                        }
                    }
                }
            }
        }
        try {
            activity.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    // 同设置恢复: 文件提供器对 .json 的 MIME 上报不统一, 不按 MIME
                    // 过滤, 内容合法性由解析校验兜住
                    type = "*/*"
                },
                REQUEST_IMPORT_SNAPSHOT
            )
        } catch (tr: Throwable) {
            sResultHandlers.remove(activity, REQUEST_IMPORT_SNAPSHOT)
            Logger.log("打开文件选择器失败")
            Logger.log(tr)
            showTbToast("无法打开文件管理器", TbToast.LENGTH_SHORT)
        }
    }

    private fun showSnapshotRestoreConfirmDialog(
        activity: Activity,
        info: CollectionSnapshotCodec.BackupInfo,
        onConfirmed: () -> Unit
    ) {
        val message = buildString {
            append("备份时间：").append(info.exportTime.ifEmpty { "未知" }).append('\n')
            append("备份模块版本：").append(info.moduleVersion.ifEmpty { "未知" }).append('\n')
            append("快照条目：").append(info.count).append(" 条\n\n")
            append("恢复将把备份中的快照合并到当前快照库（已存在的帖子不覆盖），取消收藏仍会删除对应快照。")
        }
        val alert = AlertDialog.Builder(activity, getDialogTheme(getContext()))
            .setTitle("恢复快照")
            .setMessage(message)
            .setNegativeButton(activity.getString(android.R.string.cancel), null)
            .setPositiveButton(activity.getString(android.R.string.ok)) { _, _ -> onConfirmed() }
            .create()
        alert.show()
        fixAlertDialogWidth(alert)
    }

    private fun startRootPreferenceActivity(activity: Activity) {
        if (!getIsEULAAccepted()) {
            val stringBuilder = StringBuilder().apply {
                append(strings["EULA"])
                if (isModuleBetaVersion) {
                    append("\n\n").append(strings["dev_tip"])
                }
            }

            val alert = AlertDialog.Builder(
                activity,
                getDialogTheme(getContext())
            )
                .setTitle("使用协议")
                .setMessage(stringBuilder.toString())
                .setNegativeButton(activity.getString(android.R.string.cancel), null)
                .setPositiveButton(activity.getString(android.R.string.ok)) { _, _ ->
                    putEULAAccepted()
                    startRootPreferenceActivity(activity)
                }
                .create()

            alert.show()
            fixAlertDialogWidth(alert)

        } else {
            launchProxyPage(activity, MAIN)
        }
    }

    // 统一入口: 打开模块设置代理页。PROXY_ACTIVITY 是硬编码的宿主 Activity 类名,
    // 宿主移除/改名时裸 startActivity 抛 ActivityNotFoundException 会击穿点击监听崩宿主,
    // 这里降级为提示; 页面缺失时 TSPreference.hook 的 onCreate 分发保持原样
    private fun launchProxyPage(activity: Activity, page: String) {
        try {
            activity.startActivity(Intent().apply {
                setClassName(activity, PROXY_ACTIVITY)
                putExtra("proxyPage", page)
            })
        } catch (tr: Throwable) {
            Logger.log("打开设置页失败($page): $tr")
            showTbToast("无法打开设置页，贴吧版本可能不受支持", TbToast.LENGTH_SHORT)
        }
    }

    private fun createRootPreference(activity: Activity): LinearLayout {
        val preferenceLayout = PreferenceLayout(activity)

        preferenceLayout.addView(SwitchButtonHolder(activity, "广告屏蔽", "purge", SwitchButtonHolder.TYPE_SWITCH))

        // 运行日志: 开启时沿用既有目录或调起 SAF 选择器, 关闭即取消记录。
        // 一律按偏好状态显式 turnOn/turnOff 而非 changeState: 内层 BdSwitchView
        // 可能在自身触摸链里已经自行切换过一次, changeState 会再翻一次, 造成状态错乱
        val logSwitch = SwitchButtonHolder(activity, "运行日志", "log", SwitchButtonHolder.TYPE_SWITCH)
        logSwitch.setOnButtonClickListener { _ ->
            if (getBoolean("log")) {
                // 点击监听由宿主 View 框架直接调用, 不经过 hook 包装层, 必须自防护。
                // 显式落盘 false: 不依赖 BdSwitchView 状态回调是否随 turnOff 触发,
                // 确保开关真正关闭且保持关闭, Logger.isEnabled() 立即失效
                // (turnSafely 失败时返回 false, 不落盘, 与原"turnOff 失败则不持久化"一致)
                if (logSwitch.turnSafely(false)) putBoolean("log", false)
            } else {
                // 每次开启都调起 SAF 选择器, 由用户选择日志存放文件夹;
                // 选回同一目录时 Logger.setLogDir 会沿用现有日志文件不归档
                launchLogDirPicker(activity) { dir ->
                    enableLogSwitch(logSwitch, dir)
                }
            }
        }
        preferenceLayout.addView(logSwitch)

        // 低配模式: 关闭状态点击弹出配置弹窗(与"自定义评论图标"同款)自定义各子项,
        // 开启状态点击直接关闭; 主键状态 = 任一子项开启, 由弹窗保存时统一落盘;
        // hooker/extra/LowSpecMode 在启动时按主键决定是否注册, 已注册时改子项即时生效。
        // 直接点按开关的拦截由 setOnButtonClickListener 的触摸转发承载
        // (TSPreferenceHelper: 消费触摸 + ACTION_UP 转发 performClick), 无需额外处理
        val lowSpecSwitch = SwitchButtonHolder(activity, "低配模式", "low_spec_mode", SwitchButtonHolder.TYPE_SWITCH)
        lowSpecSwitch.setOnButtonClickListener { _ ->
            if (getBoolean("low_spec_mode")) {
                // 开启状态: 点击直接关闭功能, 不出弹窗
                putBoolean("low_spec_mode", false)
                lowSpecSwitch.turnSafely(false)
            } else {
                // 关闭状态: 点击出弹窗, 保存后按"任一子项开启"落盘并同步视觉
                LowSpecMode.showConfigDialog(activity) { anyOn ->
                    lowSpecSwitch.turnSafely(anyOn)
                }
            }
        }
        preferenceLayout.addView(lowSpecSwitch)

        preferenceLayout.addView(createButton(BLOCK_MENU, null, true) { _ ->
            launchProxyPage(activity, BLOCK_MENU)
        })
        preferenceLayout.addView(createButton(SIMPLIFY_MENU, null, true) { _ ->
            launchProxyPage(activity, SIMPLIFY_MENU)
        })

        // 扩展功能行右侧内嵌设置备份入口: 备份/恢复属设置级操作, 主页直达,
        // 不再深埋子页
        val extendButton = createButton(EXTEND_MENU, null, true) { _ ->
            launchProxyPage(activity, EXTEND_MENU)
        }
        addInlineRowButton(activity, extendButton, "TS设置导出/恢复") {
            showBackupDialog(activity)
        }
        preferenceLayout.addView(extendButton)

        preferenceLayout.addView(createButton("Git仓库", null, true) { _ ->
            try {
                activity.startActivity(Intent().apply {
                    setAction("android.intent.action.VIEW")
                    setData(Uri.parse("https://github.com/zhujiu1207/TiebaTS"))
                })
            } catch (tr: Throwable) {
                // 与 TG群 同款降级: 无浏览器等场景提示, 不击穿点击监听
                showTbToast("未找到可打开链接的应用", TbToast.LENGTH_SHORT)
            }
        })

        preferenceLayout.addView(createButton("TG群", "及时获取更新", true) { _ ->
            try {
                activity.startActivity(Intent().apply {
                    setAction("android.intent.action.VIEW")
                    setData(Uri.parse("https://t.me/+bTqV6wsQMgYyNWJl"))
                })
            } catch (tr: Throwable) {
                // 无浏览器等场景降级提示, 不击穿点击监听
                showTbToast("未找到可打开链接的应用", TbToast.LENGTH_SHORT)
            }
        })

        preferenceLayout.addView(
            createButton("版本", "%s".format(Locale.CHINA, BuildConfig.VERSION_NAME), true) { _ ->
            })
        return preferenceLayout
    }

    private fun createSimplifyMenuPreference(activity: Activity): LinearLayout {
        val preferenceLayout = PreferenceLayout(activity)
        preferenceLayout.addView(SwitchButtonHolder(activity, "净化进吧", "purge_enter", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "净化我的", "purge_my", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "隐藏首页", "home_recommend", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "隐藏进吧", "enter_forum", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "隐藏发帖", "write_thread", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "隐藏消息", "im_message", SwitchButtonHolder.TYPE_SWITCH))
        // 图片查看器底部「✨AI加料」跳转胶囊, 见 HideAiCard
        preferenceLayout.addView(SwitchButtonHolder(activity, "隐藏AI加料", "hide_ai_card", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "隐藏侧边栏", "hide_sidebar", SwitchButtonHolder.TYPE_SWITCH))
        // 自定义隐藏顶部Tab: 直播/有料/关注/三角洲/S16 等 tab 名称随宿主热更新轮换,
        // 不再逐个硬编码开关(原 hide_live/hide_material/hide_follow/hide_delta/hide_s16
        // 已迁移合并); 关闭状态点击弹窗实时列出当前Tab栏条目勾选隐藏, 开启状态直接关闭;
        // 主键 = 存在已选名称, 由弹窗保存时统一落盘(HomeTopTab.showConfigDialog)
        val homeTopTabSwitch = SwitchButtonHolder(activity, "隐藏顶部Tab", "home_top_tab_hide", SwitchButtonHolder.TYPE_SWITCH)
        homeTopTabSwitch.setOnButtonClickListener { _ ->
            if (getBoolean("home_top_tab_hide")) {
                // 开启状态: 点击直接关闭功能, 不出弹窗
                putBoolean("home_top_tab_hide", false)
                homeTopTabSwitch.turnSafely(false)
            } else {
                // 关闭状态: 点击出弹窗, 保存后按"存在已选名称"落盘并同步视觉
                HomeTopTab.showConfigDialog(activity) { anyOn ->
                    homeTopTabSwitch.turnSafely(anyOn)
                }
            }
        }
        preferenceLayout.addView(homeTopTabSwitch)
        preferenceLayout.addView(SwitchButtonHolder(activity, "隐藏游戏手柄", "hide_gamepad", SwitchButtonHolder.TYPE_SWITCH))
        // 开启时 Toast 提示局限: 服务端下发 webview_data 的帖(带"疑似含AI内容"
        // 标记等场景)第一楼整体由 H5 渲染, 互动栏是 WebView 内 DOM, 原生钩点打不到。
        // setOnButtonClickListener 会替换默认点击处理, 切换须在此显式做
        // (按偏好目标态 turnOn/turnOff, 与 TYPE_SWITCH 默认处理器同口径);
        // 仅"关→开"时补 Toast 提示
        val hidePbInteractBar = SwitchButtonHolder(activity, "隐藏帖子互动栏", "hide_pb_interact_bar", SwitchButtonHolder.TYPE_SWITCH)
        hidePbInteractBar.setOnButtonClickListener { _ ->
            val turningOn = !getBoolean("hide_pb_interact_bar")
            hidePbInteractBar.turnSafely(turningOn)
            if (turningOn) {
                showTbToast("注意：对疑似含AI内容帖子无效", TbToast.LENGTH_LONG)
            }
        }
        preferenceLayout.addView(hidePbInteractBar)
        preferenceLayout.addView(SwitchButtonHolder(activity, "隐藏消息页群聊横幅", "purge_chat_float", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "隐藏吧页面签到弹窗", "hide_sign_popup", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "折叠吧内置顶区", "fold_top_card_view", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "只推荐已关注的吧", "follow_filter", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "首页搜索栏固定为放大镜", "home_search_icon", SwitchButtonHolder.TYPE_SWITCH))

        return preferenceLayout
    }

    private fun createExtendMenuPreference(activity: Activity): LinearLayout {
        val preferenceLayout = PreferenceLayout(activity)

        preferenceLayout.addView(SwitchButtonHolder(activity, "一键抽奖", "one_key_lottery", SwitchButtonHolder.TYPE_SWITCH))

        val autoSign = SwitchButtonHolder(activity, "自动签到", "auto_sign", SwitchButtonHolder.TYPE_SWITCH)
        autoSign.setOnButtonClickListener { _ ->
            if (!getIsAutoSignEnabled()) {
                val alert = AlertDialog.Builder(
                    activity,
                    getDialogTheme(getContext())
                )
                    .setTitle("提示")
                    .setMessage("这是一个需要网络请求并且有封号风险的功能，您需要自行承担使用此功能的风险，请谨慎使用！")
                    .setNegativeButton(activity.getString(android.R.string.cancel), null)
                    .setPositiveButton(activity.getString(android.R.string.ok)) { _, _ ->
                        putAutoSignEnabled()
                        // 同 TYPE_SWITCH 默认路径: 反射漂移时降级提示, 不击穿宿主主线程
                        autoSign.turnSafely(true)
                    }
                    .create()
                alert.show()
                fixAlertDialogWidth(alert)

            } else {
                autoSign.turnSafely()
            }
        }
        preferenceLayout.addView(autoSign)

        // 自动打开签到界面: 无网络请求/无封号风险(仅拉起宿主一键签到页), 开启时
        // 弹提示说明触发时机(仅每天首次启动贴吧), 关闭走默认切换
        val autoOpenSign = SwitchButtonHolder(activity, "自动打开签到界面", "auto_open_sign", SwitchButtonHolder.TYPE_SWITCH)
        autoOpenSign.setOnButtonClickListener { _ ->
            if (!getBoolean("auto_open_sign")) {
                val alert = AlertDialog.Builder(
                    activity,
                    getDialogTheme(getContext())
                )
                    .setTitle("提示")
                    .setMessage("开启后每天首次启动贴吧时自动打开签到界面，当天后续启动不会重复弹出。")
                    .setNegativeButton(activity.getString(android.R.string.cancel), null)
                    .setPositiveButton(activity.getString(android.R.string.ok)) { _, _ ->
                        putBoolean("auto_open_sign", true)
                        // 同自动签到的确认弹窗路径: 反射漂移时降级提示, 不击穿宿主主线程
                        autoOpenSign.turnSafely(true)
                    }
                    .create()
                alert.show()
                fixAlertDialogWidth(alert)
            } else {
                autoOpenSign.turnSafely()
            }
        }
        preferenceLayout.addView(autoOpenSign)

        preferenceLayout.addView(SwitchButtonHolder(activity, "隐藏小红点", "red_tip", SwitchButtonHolder.TYPE_SWITCH))

        // 自动查看原图: 主开关与"WiFi下生效"合并为一行, WiFi 限定经行内文字
        // 按钮切换(形态同帖子收藏快照行的"导出/恢复")——两行拆分挤占设置页
        // 空间且子开关独立成行易被误当独立功能; 偏好键 origin_src_only_wifi
        // 保持不变, 旧用户已存的 WiFi 限定状态无损延续。行内按钮文案实时反映
        // 当前状态(开/关), 点击即切换; 主开关关闭时整行隐藏(开关随行消失),
        // 无需单独控制行内按钮可见性
        val originSrcButton = SwitchButtonHolder(activity, "自动查看原图", "origin_src", SwitchButtonHolder.TYPE_SWITCH)
        preferenceLayout.addView(originSrcButton)
        // 行内"WiFi下生效"按钮: 引用由返回值直取(2026-12-17 审查轮收敛, 不再
        // 按文本前缀遍历反查), 点击切换偏好后直接改文案。按钮引用在 lambda
        // 之后才能赋值, 先声明可空局部再回填(Array<TextView?> 单元素即可变
        // 持有; lambda 构建失败时为 null, 点击回调本就不会被触发)
        // 降级语义闭环: addInlineRowButton 返回 null 意味着按钮未创建, onClick
        // 自然不可达, wifiGateRef[0]?.text 空安全调用无实际失效路径
        val wifiGateRef = arrayOfNulls<android.widget.TextView>(1)
        val wifiGateButton = addInlineRowButton(activity, originSrcButton.switchButton, wifiGateLabel()) {
            putBoolean("origin_src_only_wifi", !getBoolean("origin_src_only_wifi"))
            wifiGateRef[0]?.text = wifiGateLabel()
        }
        wifiGateRef[0] = wifiGateButton

        // 帖子收藏快照: 收藏成功时自动保存该帖首屏快照, 取消收藏自动删除对应
        // 快照(快照始终跟随收藏状态)。开启直接生效(无配置弹窗); 关闭仅停止
        // 采集与回放, 已保存数据保留(收藏数据是用户主动筛选的, 误关不应丢);
        // 行内"导出/恢复"按钮提供快照备份的导出、合并恢复与清空。
        // hooker 按 collect_snapshot 键注册(activeHookerKeys)
        val threadSnapshot = SwitchButtonHolder(activity, "帖子收藏快照", "collect_snapshot", SwitchButtonHolder.TYPE_SWITCH)
        threadSnapshot.setOnButtonClickListener { _ ->
            if (!getBoolean("collect_snapshot")) {
                // 同自动签到确认弹窗路径: 反射漂移时降级提示, 不击穿宿主主线程
                threadSnapshot.turnSafely(true)
            } else {
                threadSnapshot.turnSafely(false)
            }
        }
        preferenceLayout.addView(threadSnapshot)
        // 行内"导出/恢复"入口: addInlineRowButton 的 row 参数是整行 LinearLayout
        // (switchButton 本体), 其首个 child = 权重标题区; 与主页"扩展功能"行的
        // "TS设置导出/恢复"内嵌入口同款形态
        addInlineRowButton(activity, threadSnapshot.switchButton, "导出/恢复") {
            showSnapshotBackupDialog(activity)
        }

        preferenceLayout.addView(SwitchButtonHolder(activity, "弹窗自由复制", "select_clipboard", SwitchButtonHolder.TYPE_SWITCH))

        // 修改楼中楼排序: 开启时弹二级选择弹窗让用户选默认排序(最早/最晚),
        // 关闭走默认切换。默认序存独立字符串键 sub_pb_latest_sort_default
        // ("early"/"latest", 缺省 earliest), 由 SubPbLatestSort hooker 注入 JS 时读取
        val subPbLatestSort = SwitchButtonHolder(activity, "修改楼中楼排序", "sub_pb_latest_sort", SwitchButtonHolder.TYPE_SWITCH)
        subPbLatestSort.setOnButtonClickListener { _ ->
            if (!getBoolean("sub_pb_latest_sort")) {
                val alert = AlertDialog.Builder(
                    activity,
                    getDialogTheme(getContext())
                )
                    .setTitle("选择默认排序")
                    .setSingleChoiceItems(arrayOf("最早", "最晚"), if (getString("sub_pb_latest_sort_default") == "latest") 1 else 0) { dialog, which ->
                        putString("sub_pb_latest_sort_default", if (which == 1) "latest" else "early")
                        putBoolean("sub_pb_latest_sort", true)
                        dialog.dismiss()
                        // 同自动签到确认弹窗路径: 反射漂移时降级提示, 不击穿宿主主线程
                        subPbLatestSort.turnSafely(true)
                    }
                    .setNegativeButton(activity.getString(android.R.string.cancel)) { dialog, _ ->
                        dialog.dismiss()
                        // 用户取消视为放弃开启: 开关弹回关闭态, 偏好不落盘
                        subPbLatestSort.turnSafely(false, toastOnFailure = false)
                    }
                    .create()
                alert.show()
                fixAlertDialogWidth(alert)
            } else {
                subPbLatestSort.turnSafely()
            }
        }
        preferenceLayout.addView(subPbLatestSort)

        // 修改表情图预览: 点击表情改为打开大图查看器(替代原生"添加表情/加料"弹层)。
        // 与"修改楼中楼排序"同属帖子浏览体验, 就近聚合
        preferenceLayout.addView(SwitchButtonHolder(activity, "修改表情图预览", "emo_image_viewer", SwitchButtonHolder.TYPE_SWITCH))

        // 自定义评论图标: 打开开关先弹配置弹窗, 保存后才开启并生效
        val commentToolbar = SwitchButtonHolder(activity, "自定义评论图标", "comment_toolbar", SwitchButtonHolder.TYPE_SWITCH)
        commentToolbar.setOnButtonClickListener { _ ->
            if (!getBoolean("comment_toolbar")) {
                CommentToolbar.showConfigDialog(activity) {
                    commentToolbar.turnSafely(true)
                }
            } else {
                commentToolbar.turnSafely()
            }
        }
        preferenceLayout.addView(commentToolbar)

        preferenceLayout.addView(SwitchButtonHolder(activity, "浏览历史增加搜索", "history_cache", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "吧内页面默认最新", "frs_tab", SwitchButtonHolder.TYPE_SWITCH))

        // 自定义字体大小: 开启时弹配置弹窗(标题/正文/回复/楼中楼二级窗口
        // 字号滑条), 保存后开启; 关闭走默认切换。hooker 按 custom_font_size
        // 键注册(activeHookerKeys), 字号回调实时读偏好。
        // 置于"吧内页面默认最新"之后: 功能域同属帖子浏览体验, 就近聚合
        val customFontSize2 = SwitchButtonHolder(activity, "自定义帖子字体大小", CustomFontSize.KEY_SWITCH, SwitchButtonHolder.TYPE_SWITCH)
        customFontSize2.setOnButtonClickListener { _ ->
            if (!getBoolean(CustomFontSize.KEY_SWITCH)) {
                CustomFontSize.showConfigDialog(activity) {
                    // 同自动签到确认弹窗路径: 反射漂移时降级提示, 不击穿宿主主线程
                    customFontSize2.turnSafely(true, toastOnFailure = false)
                }
            } else {
                customFontSize2.turnSafely()
            }
        }
        preferenceLayout.addView(customFontSize2)
        preferenceLayout.addView(SwitchButtonHolder(activity, "消息起始页面改为通知", "msg_center_tab", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "长按下载保存全部图片", "save_images", SwitchButtonHolder.TYPE_SWITCH))

        preferenceLayout.addView(SwitchButtonHolder(activity, "禁用更新提示", "remove_update", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "禁用帖子手势", "forbid_gesture", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "禁止云端热更新", "freeze_hot_update", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "禁止首页自动刷新", "auto_refresh", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "禁止检测通知开启状态", "notification_detect", SwitchButtonHolder.TYPE_SWITCH))

        return preferenceLayout
    }

    // 持久化 log 开关、写会话头并点亮开关。先持久化再写日志: Logger.log 写入前
    // 检查 isEnabled(), turnOn 的持久化发生在这两行之后会让会话头永远落不了盘
    private fun enableLogSwitch(logSwitch: SwitchButtonHolder, dir: String) {
        putBoolean("log", true)
        Logger.logSessionStart()
        Logger.log("日志功能已开启, 保存到: $dir")
        logSwitch.turnSafely(true)
        // 日志写入前实时检查 log 开关且目录已落盘, 开启即生效, 无需重启
        showTbToast("日志将保存到\n$dir", 5000)
    }

    private fun createBlockMenuPreference(activity: Activity): LinearLayout {
        val preferenceLayout = PreferenceLayout(activity)
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽小卖部", "retail_store", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽首页视频贴", "purge_video", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽首页求助贴", "purge_help_post", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽首页回复贴", "purge_reply_post", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽首页投票贴", "purge_vote_post", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽首页抽奖贴", "purge_lottery_post", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽首页直播贴", "purge_live_post", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽首页悬赏贴", "purge_bounty_post", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽首页带货贴", "purge_goods_post", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽首页打分贴", "purge_score_post", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽首页游戏推广贴", "purge_game_promo_post", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽热点与热点TOP", "purge_hot_post", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽可能感兴趣的吧", "purge_recommend_forum", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽帖子吧友在讨论", "purge_share_chatroom", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽帖子相似内容推荐", "purge_similar_thread", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "屏蔽邀您回答与吧广播", "msg_center_purge", SwitchButtonHolder.TYPE_SWITCH))
        preferenceLayout.addView(SwitchButtonHolder(activity, "过滤吧内帖子", "frs_page_filter", SwitchButtonHolder.TYPE_DIALOG, "keyword_hint"))
        preferenceLayout.addView(SwitchButtonHolder(activity, "过滤帖子回复", "content_filter", SwitchButtonHolder.TYPE_DIALOG, "content_hint"))
        preferenceLayout.addView(SwitchButtonHolder(activity, "过滤用户", "user_filter", SwitchButtonHolder.TYPE_DIALOG, "id_hint"))

        return preferenceLayout
    }

    companion object {
        const val MAIN: String = "贴吧TS设置"
        const val BLOCK_MENU: String = "屏蔽菜单"
        const val SIMPLIFY_MENU: String = "精简菜单"
        const val EXTEND_MENU: String = "扩展功能"
        private const val PROXY_ACTIVITY = "com.baidu.tieba.setting.forbiddenforum.ForbiddenForumActivity"
        private const val REQUEST_LOG_DIR = 5141
        private const val REQUEST_EXPORT_SETTINGS = 5142
        private const val REQUEST_IMPORT_SETTINGS = 5143

        // 帖子收藏快照导出/恢复请求码: 与设置导出/恢复共用 sResultHandlers 注册表
        private const val REQUEST_EXPORT_SNAPSHOT = 5144
        private const val REQUEST_IMPORT_SNAPSHOT = 5145

        // SAF 选择器的待处理回调(日志目录/设置导出/设置恢复共用), onActivityResult
        // hook 按请求码派发并消费; 页面销毁时清空, 选择器不返回时不残留对页面的引用
        private val sResultHandlers = PickerResults<Activity, Intent>()
    }
}
