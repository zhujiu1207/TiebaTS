package gm.tieba.tabswitch.hooker.deobfuscation

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import gm.tieba.tabswitch.bridge.XposedBridge
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.BuildConfig
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.logBoth
import gm.tieba.tabswitch.dao.AcRules
import gm.tieba.tabswitch.dao.Preferences
import gm.tieba.tabswitch.dao.Preferences.getSignature
import gm.tieba.tabswitch.util.restart
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.max

object DeobfuscationHelper {

    private const val SIGNATURE_DATA_START_OFFSET = 32
    private const val SIGNATURE_SIZE = 20
    private val DEX_ENTRY = Regex("""classes(\d*)?\.dex""")

    // 规则内容抽样验证的样本量: 全表约 50 条, 抽 8 条的漏检概率对"个别脏规则"
    // 是可接受的(脏规则由 hooker 消费侧逐条隔离兜底), 验证本身只在"跳过重建"
    // 捷径前跑一次, 8 次 ClassLoader 查找约毫秒级
    private const val SAMPLE_SIZE = 8

    lateinit var sCurrentTbVersion: String

    fun calcSignature(dataStoreInput: InputStream): ByteArray {
        val md: MessageDigest = try {
            MessageDigest.getInstance("SHA-1")
        } catch (ex: NoSuchAlgorithmException) {
            throw RuntimeException(ex)
        }

        // skip 契约允许少跳, 循环补足到目标偏移
        var toSkip = SIGNATURE_DATA_START_OFFSET.toLong()
        while (toSkip > 0) {
            val skipped = dataStoreInput.skip(toSkip)
            if (skipped <= 0) break
            toSkip -= skipped
        }
        val buffer = ByteArray(4 * 1024)

        dataStoreInput.use { input ->
            generateSequence { input.read(buffer).takeIf { it >= 0 } }
                .forEach { bytesRead -> md.update(buffer, 0, bytesRead) }
        }

        return md.digest().also { signature ->
            check(signature.size == SIGNATURE_SIZE) { "unexpected digest write: ${signature.size} bytes" }
        }
    }

    fun isVersionChanged(context: Context): Boolean {
        return Preferences.getConfigString("deobfs_version", "unknown") != getTbVersion(context)
    }

    // 反混淆连续失败计数(熔断用): DexKit 对某版本宿主彻底失效时避免每次启动重试。
    // 计数绑定失败时的贴吧版本: 版本变化(升级贴吧/换回受支持版本)即自动清零重试;
    // 失败+1, 成功或 dex 未变更时清零
    fun getDeobfsFailCount(context: Context): Int {
        if (Preferences.getConfigString("deobfs_fail_tb") != getTbVersion(context)) {
            return 0
        }
        return Preferences.getConfigInt("deobfs_fail_count", 0)
    }

    fun incDeobfsFailCount(context: Context): Int {
        val count = getDeobfsFailCount(context) + 1
        Preferences.putConfigInt("deobfs_fail_count", count)
        Preferences.putConfigString("deobfs_fail_tb", getTbVersion(context))
        return count
    }

    fun resetDeobfsFailCount(context: Context) {
        Preferences.putConfigInt("deobfs_fail_count", 0)
        Preferences.putConfigString("deobfs_fail_tb", getTbVersion(context))
    }

    fun isDexChanged(context: Context): Boolean {
        return try {
            ZipFile(File(context.packageResourcePath)).use { zipFile ->
                dexSignatureHash(zipFile) != getSignature()
            }
        } catch (e: IOException) {
            // 读不了 APK 时按"已变更"处理(走完整反混淆并在失败时计入熔断),
            // 与调用方的异常口径一致; 返回 false 会沿"未变更"捷径跳过自愈
            logBoth(e)
            true
        }
    }

    // 规则库完整性防护: "dex 未变更→跳过重建"捷径存在结构性漏洞——库被清空/删除而
    // 签名偏好仍在时, 捷径永远跳过重建, 规则永久缺失, 每次启动弹"规则异常"死循环。
    // 反混淆成功时记录当时写入的规则条数, 走捷径前核对库中实际条数即可堵住该状态。
    // 条数不匹配(库被清空/上次写入中断)→ 回落完整反混淆自愈;
    // 条数一致→ 维持捷径, 部分特征漂移仍按既有"规则异常"弹窗路径提示。
    private const val KEY_RULE_COUNT = "deobfs_rule_count"

    fun saveRuleCount(count: Int) {
        Preferences.putConfigInt(KEY_RULE_COUNT, count)
    }

    fun getRuleCount(): Int {
        return Preferences.getConfigInt(KEY_RULE_COUNT, -1)
    }

    // 反混淆时(或本版本模块完成完整 hooker 加载时)写入的模块身份。
    // 模块更新引入新 matcher 后, 启动时据此判定"需要自动补扫": 与当前身份
    // 不一致即允许补扫; 反混淆完成或本版本完成完整加载后落盘, 天然防循环
    // (补扫后规则仍缺失则身份已一致, 回落对话框)。
    // 用 versionName(versionCode) 复合串而非裸 versionCode: 发版环境无 git,
    // versionCode 恒定, 裸 versionCode 无法感知版本更新
    private const val KEY_MODULE_ID = "deobfs_module_id"

    fun currentModuleId(): String {
        return "${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
    }

    fun getDeobfsModuleId(): String? {
        return try {
            Preferences.getConfigString(KEY_MODULE_ID)
        } catch (ignored: Throwable) {
            null
        }
    }

    fun saveDeobfsModuleId(moduleId: String) {
        try {
            Preferences.putConfigString(KEY_MODULE_ID, moduleId)
        } catch (ignored: Throwable) {
        }
    }

    internal fun ruleCountMatches(expected: Int, actual: Int): Boolean =
        actual > 0 && (expected < 0 || actual == expected)

    fun isRuleStoreIntact(matchers: List<Matcher>): Boolean {
        val expected = getRuleCount()
        val actual = AcRules.countAll()
        // 旧版本未记录预期条数: 降级为"非空即通过", 只拦截库被清空的场景
        if (ruleCountMatches(expected, actual)) {
            if (AcRules.findMissing(matchers.map { it.toString() }).isNotEmpty()) return false
            // 条数完整再验内容: 抽样规则的 class 必须能在宿主 ClassLoader 里加载、
            // method 必须在该类(含父类)上真实存在——拦"条数对但内容错"(特征歧义
            // 写入错误目标/历史脏规则)。类加载失败不判无效: 宿主 dex 校验已保证
            // 签名一致, 类缺失只可能是抽样抽到了版本门槛外的旧规则, 属正常降级
            // (findMissing 会在主流程逐条隔离), 不作为重建触发条件
            val broken = runCatching { sampleBrokenRules() }.getOrNull()
            if (broken != null && broken > 0) {
                logBoth("规则库内容抽样异常: $broken 条规则的定位目标不存在")
                return false
            }
            return true
        }
        return false
    }

    // 抽样验证规则内容: 类可加载时核对其方法存在性(按名不按签名——规则的 method
    // 就是裸方法名, hooker 消费侧按名+参数形状自行过滤, 这里同口径)。验证失败
    // (sClassLoader 未初始化等)抛给调用方 runCatching, 按"无法验证"处理放行
    private fun sampleBrokenRules(): Int {
        val sampled = AcRules.sampleRules(SAMPLE_SIZE)
        var broken = 0
        for (rule in sampled) {
            val valid = runCatching {
                val clazz = XposedHelpers.findClassIfExists(rule.clazz, XposedContext.sClassLoader)
                    ?: return@runCatching null // 类不存在: 版本门槛外的旧规则, 不算内容错
                hasRuleTarget(clazz, rule.method)
            }.getOrNull()
            if (valid == false) broken++
        }
        return broken
    }

    internal fun hasRuleTarget(clazz: Class<*>, name: String): Boolean = when (name) {
        "<init>" -> clazz.declaredConstructors.isNotEmpty()
        else -> clazz.declaredMethods.any { it.name == name } || clazz.methods.any { it.name == name }
    }

    // 反混淆关键事件记录(与日志开关无关, 与失败计数同类): 开始/跳过/自愈/成败
    // 覆盖式写入 TS_config, 导出日志时随诊断摘要输出, 补上"日志开关未开导致
    // 反混淆过程完全不可见"的排查盲区。只记事件不记日志, 不违反开关约定
    fun recordDeobfsRun(event: String) {
        try {
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date())
            Preferences.putConfigString("deobfs_last_run", "$time $event")
        } catch (ignored: Throwable) {
        }
    }

    fun getDeobfsRun(): String {
        return try {
            Preferences.getConfigString("deobfs_last_run", "none") ?: "none"
        } catch (ignored: Throwable) {
            "none"
        }
    }

    fun getDeobfsVersion(): String {
        return try {
            Preferences.getConfigString("deobfs_version", "none") ?: "none"
        } catch (ignored: Throwable) {
            "none"
        }
    }

    /** Produces one stable signature for every classes*.dex entry in the APK. */
    fun dexSignatureHash(zipFile: ZipFile): Int {
        val entries = zipFile.entries().asSequence()
            .filter { it.name.matches(DEX_ENTRY) }
            .sortedBy { it.name }
            .toList()
        if (entries.isEmpty()) return 0
        return entries.fold(1) { acc, entry ->
            zipFile.getInputStream(entry).use { input ->
                31 * acc + calcSignature(input).contentHashCode()
            }
        }
    }

    @Suppress("DEPRECATION")
    fun getTbVersion(context: Context): String {
        // 结果按包名缓存: 启动/日志/失败计数等多处反复调用, 每次 PackageManager
        // binder 查询不值得; 版本在进程内不变
        sTbVersionCache[context.packageName]?.let { return it }
        val pm = context.packageManager
        val version: String = try {
            val applicationInfo = pm.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
            // compileSdk 37 起 versionName 标注为 @Nullable（Android 15 起
            // PackageInfo.versionName 允许为 null），这里显式收敛为非空：
            // 取不到版本号时降级为 "unknown"，避免把 null/"null" 写进规则版本门槛比较
            val resolved: String? = when (applicationInfo.metaData["versionType"] as Int?) {
                3 -> pm.getPackageInfo(context.packageName, 0).versionName
                2 -> applicationInfo.metaData["grayVersion"]?.toString()
                1 -> applicationInfo.metaData["subVersion"]?.toString()
                else -> throw PackageManager.NameNotFoundException("unknown tb version")
            }
            resolved ?: "unknown"
        } catch (e: PackageManager.NameNotFoundException) {
            logBoth(e)
            "unknown"
        } catch (e: NullPointerException) {
            // metaData 缺少 versionType/grayVersion/subVersion 键时(平台类型为 null)降级, 不阻断宿主启动
            logBoth(e)
            "unknown"
        }
        sTbVersionCache[context.packageName] = version
        return version
    }

    private val sTbVersionCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun markDeobfsVersion(version: String) {
        Preferences.putConfigString("deobfs_version", version)
    }

    // "重试并导出日志"路径专用: 落盘版本标记(触发下次启动的反混淆判定)后立即重启。
    // 常规反混淆流程的版本落盘改由 markDeobfsVersion 在扫描完成时执行,
    // 重启改由用户在完成对话框确认
    fun saveAndRestart(activity: Activity, version: String) {
        markDeobfsVersion(version)
        restart(activity)
    }

    // Adapted from https://stackoverflow.com/questions/198431/how-do-you-compare-two-version-strings-in-java
    fun isTbSatisfyVersionRequirement(requiredVersion: String): Boolean {
        val currParts = sCurrentTbVersion.split(".")
        val reqParts = requiredVersion.split(".")

        val length = max(currParts.size, reqParts.size)
        for (i in 0 until length) {
            try {
                val currPart = currParts.getOrNull(i)?.toInt() ?: 0
                val reqPart = reqParts.getOrNull(i)?.toInt() ?: 0
                if (currPart != reqPart) {
                    return currPart > reqPart
                }
            } catch (e: NumberFormatException) {
                return false
            }
        }
        return true
    }

    // Inclusive of both ends
    fun isTbBetweenVersionRequirement(lower: String, upper: String): Boolean {
        return (isTbSatisfyVersionRequirement(lower)
                && (!isTbSatisfyVersionRequirement(upper) || sCurrentTbVersion == upper))
    }

    // 失败弹窗"原因:"段的提炼规则表。顺序即优先级: 首个命中者生效。每条 =
    // (全链文本匹配子串, 用户向文案)。2026-12-16 用户反馈定案: libdexkit 三路
    // 加载全败时决定性的 linker 原文(is 64-bit instead of 32-bit 等)藏在
    // suppressed 链深处, 600 字符截断后弹窗只见聚合 ULE 首行, 用户无从得知
    // 真正原因; 这里把高频根因翻成可行动的一句话。匹配走小写化包含, 对
    // cause + cause chain + suppressed 全树拼接出的文本做子串查找,
    // 不依赖异常类型与嵌套层级
    private val FAILURE_HINTS = listOf(
        // 32 位宿主进程装单 arm64 模块(2026-11-25 vivo 真机/2026-12-16 用户反馈
        // 两例实证, dlopen 原文逐字为 "is 64-bit instead of 32-bit")
        "is 64-bit instead of 32-bit" to
            "宿主贴吧是 32 位进程, 模块仅含 64 位库, 反混淆无法执行。\n" +
            "请换装 64 位(arm64-v8a)贴吧安装包后重试",
        // 16KB 页内核设备载 4KB 对齐旧库(dexkit 2.0.6 前科, 现行 2.3.1 已对齐,
        // 保留此腿防依赖降级/缓存旧包复发)
        "page size" to "设备内核页大小与库对齐不符, 库被拒载",
    )

    // 弹窗"原因:"行未命中任何已知模式时的兜底文案: 提示用户导出获取根因,
    // 不暴露原始异常文本(完整堆栈由"导出"按钮承载)
    private const val FAILURE_REASON_FALLBACK =
        "未知原因, 请点下方\"导出\"反馈日志"

    /**
     * 从失败异常链提炼用户可读的根因, 供反混淆失败弹窗的"原因:"段显示。
     *
     * <p>输入是 [DexKitLoader.ensureLoaded] 抛出的聚合异常(各级失败以 suppressed
     * 挂载)或反混淆流程的任意 Throwable。决定性原文通常在 suppressed 链深处,
     * 而 [Throwable.toString] 不打印 suppressed(只有 printStackTrace 会), 必须
     * 显式递归遍历 cause chain + suppressed 树拼接全文再子串匹配。纯字符串
     * 处理, JVM 单测可直接覆盖(用例异常链逐字取自 2026-12-16 用户日志)。
     */
    fun rootCauseOf(cause: Throwable): String {
        val text = StringBuilder()
        // 防御环: 异常链理论上无环(JVM 禁止自因), 深度上限仅防第三方实现异常
        fun walk(tr: Throwable, depth: Int) {
            if (depth > 16) return
            text.append(tr.javaClass.name).append(": ").append(tr.message).append('\n')
            tr.cause?.let { walk(it, depth + 1) }
            for (suppressed in tr.suppressed) walk(suppressed, depth + 1)
        }
        walk(cause, 0)
        val lower = text.toString().lowercase()
        for ((needle, reason) in FAILURE_HINTS) {
            if (needle in lower) return reason
        }
        return FAILURE_REASON_FALLBACK
    }
}
