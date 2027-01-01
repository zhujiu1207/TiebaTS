package gm.tieba.tabswitch.hooker.auto

import gm.tieba.tabswitch.XposedContext.Companion.findClass
import gm.tieba.tabswitch.bridge.XC_MethodHook
import gm.tieba.tabswitch.bridge.XC_MethodHook.XC_MethodReplacement
import gm.tieba.tabswitch.bridge.XposedBridge
import gm.tieba.tabswitch.bridge.XposedHelpers

// 自适应转换链学习子系统：旁听 TbTextMsg 构造从调用栈识别转换器类，挂钩其双向
// 转换方法；接收方向替换为带毒消息屏蔽的实现，发送方向只做链路学习。
// 从 OneKeyLottery 原文搬移（逐字保留注释）。
internal object LotteryChainLearner {

    // 自适应转换链识别失败的最大重试次数（每次重试都抓调用栈+扫描方法，成本高）
    private const val MAX_LEARN_ATTEMPTS = 5

    // 仅缓存匹配到的文本转换器。未命中时允许后续调用重试，避免锁死初始化时序。
    @Volatile
    private var registered: LotteryTextConverter? = null
    @Volatile
    private var learned: Any? = null
    @Volatile
    private var mConvHooked = false
    // 转换链识别失败重试计数（见 hook() 中 TbTextMsg 构造 hook 的上限保护）
    private val mLearnAttempts = java.util.concurrent.atomic.AtomicInteger(0)

    private fun registeredConverter(): LotteryTextConverter? {
        registered?.let { return it }
        return resolveTextConverter(
            findClass(LOTTERY_TEXT_MSG), findClass(LOTTERY_BASE_MSG), findClass(LOTTERY_CHAT_MSG_SDK), ::findClass
        )?.also { registered = it }
    }

    internal fun isReady(): Boolean = learned != null || registeredConverter() != null

    internal fun convertText(message: Any): Any? {
        runCatching { registeredConverter()?.convert(message) }
            .onFailure { lotteryTsLog("一键抽奖 注册表转换异常 -- "+(it.cause ?: it)) }
            .getOrNull()?.let { return it }
        val converter = learned ?: return null
        return runCatching {
            bindLearnedTextConverter(
                converter, findClass(LOTTERY_BASE_MSG), findClass(LOTTERY_CHAT_MSG_SDK), ::findClass
            )?.convert(message)
        }.onFailure { lotteryTsLog("一键抽奖 自适应转换异常 -- "+(it.cause ?: it)) }.getOrNull()
    }

    // 注册表漂移时仍可从消息流量识别双向转换器；接收方向也用于消息过滤。
    internal fun install() {
        runCatching {
            val tbMsgClass = findClass(LOTTERY_TEXT_MSG)
            XposedBridge.hookAllConstructors(tbMsgClass, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (mConvHooked || learned != null) return
                    // 识别失败(版本漂移导致栈里找不到转换器)时最多重试 MAX_LEARN_ATTEMPTS 次:
                    // 每次学习都要抓调用栈+扫描方法, 无上限会让每条 IM 消息构造都空转一次
                    if (mLearnAttempts.incrementAndGet() > MAX_LEARN_ATTEMPTS) return
                    runCatching { learnConverterClasses() }
                        .onFailure { lotteryTsLog("一键抽奖 转换链学习异常: $it") }
                }
            })
        }.onFailure { lotteryTsLog("一键抽奖 hook(转换链学习)注册失败: $it") }
    }

    // 从当前调用栈（TbTextMsg 构造处）识别 vea 转换器类，挂钩其双向转换方法：
    // 发送方向只做链路学习（供抽奖发送使用）；接收方向替换为带毒消息屏蔽的实现——
    // 客户端转换器对未知类型/未知 notify_cmd 的消息直接抛异常，多播、进房同步、
    // 历史加载全走这同一个转换器，一个毒消息即可让频道卡死（收不到任何新消息）。
    // 转换异常（含毒消息判定命中）时直接返回 null 丢弃该条（既有行为，审查轮仅
    // 修正注释——旧注释"以占位文本消息顶替"描述的实现从未存在）: 批次内其余
    // 条目照常转换，该条不产生任何数据。宿主对 null 转换结果的容忍度未经专项
    // 实证（毒消息样本触发路径较罕见），若模拟器复现毒消息场景异常需回查此处；
    // 不构造占位消息，避免伪造条目混入列表
    private fun learnConverterClasses() {
        val tbBaseMsgClass = findClass(LOTTERY_BASE_MSG)
        val chatMsgSdkClass = findClass(LOTTERY_CHAT_MSG_SDK)
        val frames = Thread.currentThread().stackTrace
            .map { it.className }
            .filter { it.startsWith("com.baidu.tieba") && !it.startsWith("com.baidu.tieba.im.lib.socket") }
        for (clsName in frames.distinct()) {
            val clazz = runCatching { findClass(clsName) }.getOrNull() ?: continue
            val sendM = clazz.declaredMethods.firstOrNull {
                !it.isSynthetic && it.parameterTypes.size == 2 &&
                    tbBaseMsgClass.isAssignableFrom(it.parameterTypes[1]) &&
                    chatMsgSdkClass.isAssignableFrom(it.returnType)
            } ?: continue
            val recvMs = clazz.declaredMethods.filter {
                !it.isSynthetic && it.parameterTypes.size == 2 &&
                    chatMsgSdkClass.isAssignableFrom(it.parameterTypes[1]) &&
                    tbBaseMsgClass.isAssignableFrom(it.returnType)
            }
            if (recvMs.isEmpty()) continue
            mConvHooked = true
            lotteryTsLog(
                "一键抽奖 自适应转换链：识别到 vea=$clsName send=${sendM.name} " +
                    "recv=${recvMs.joinToString(".") { it.name }}，等待消息流量捕获实例"
            )
            var hookedAny = false
            runCatching {
                XposedBridge.hookMethod(sendM, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        learnChainFrom(param)
                    }
                }).also { hookedAny = true }
            }
            for (m in recvMs) {
                runCatching {
                    XposedBridge.hookMethod(m, object : XC_MethodReplacement() {
                        override fun replaceHookedMethod(param: MethodHookParam): Any? {
                            learnChainFrom(param)
                            val sdkMsg = param.args.getOrNull(1)
                            val result = try {
                                XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args)
                            } catch (tr: Throwable) {
                                XposedBridge.log(
                                    "一键抽奖 毒消息已屏蔽: ${tr.javaClass.simpleName}:${tr.message?.take(60)} " +
                                        "msg=${runCatching { LotteryPoisonGuard.describeSdkMsg(sdkMsg) }.getOrNull()}"
                                )
                                return null
                            }
                            // 转换成功但属于刷毒账号或伪造了未来时间戳的毒消息（多播入口
                            // 拦不到的进房同步/历史加载路径）同样丢弃——占位会带着毒消息的
                            // 高位 msgId 继续钉在列表"最新"位置，丢弃才是真屏蔽
                            if (sdkMsg != null && (runCatching {
                                    lotteryIsBlockedSpamNick(XposedHelpers.callMethod(sdkMsg, "getNickName") as? String)
                                }.getOrDefault(false) ||
                                    runCatching { LotteryPoisonGuard.isFutureDated(sdkMsg) }.getOrDefault(false))
                            ) {
                                // 历史加载/进房同步单批可达 60 条且周期性重拉,
                                // 逐条 tsLog 会刷盘挤占 Logger 异步队列, 走共用聚合窗口
                                LotteryPoisonGuard.countPoisonBlockedAndFlushIfDue(1)
                                return null
                            }
                            return result
                        }
                    }).also { hookedAny = true }
                }
            }
            // 全部挂钩失败时回退 mConvHooked，让下一次 TbTextMsg 构造还能重试学习链
            if (!hookedAny) mConvHooked = false
            return
        }
    }

    // 私聊和群聊共用转换器接口，收消息时捕获的策略不能用于群聊。
    private fun learnChainFrom(param: XC_MethodHook.MethodHookParam) {
        if (learned != null) return
        val converter = param.thisObject ?: return
        learned = converter
        lotteryTsLog("一键抽奖 自适应转换链学习成功: "+converter.javaClass.name)
    }
}
