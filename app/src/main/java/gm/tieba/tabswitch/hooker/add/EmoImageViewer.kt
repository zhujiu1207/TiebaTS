package gm.tieba.tabswitch.hooker.add

import android.view.View
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.logBoth
import gm.tieba.tabswitch.util.getCurrentActivity

/**
 * 表情大图预览: 点击帖子/楼中楼里的表情(野表情/meme 与 AI 表情)改为打开宿主
 * 普通图片的大图查看器(ImageViewerActivity), 替代原生的"添加表情/加料/相关
 * 表情"详情弹层(EmotionDetailActivity / H5 表情面板)。原生弹层只给一张小图
 * 且不能缩放/保存, 换大图查看器后 GIF 自动按动图播放(渲染层按 URL 判型),
 * 并与"长按下载保存全部图片"(SaveImages)共享同一查看器, 表情也能长按保存。
 *
 * == 钩点选择(2026-12-22 实测三版本反编译目录回核) ==
 *
 * 宿主表情点击链: TbRichTextView 内部类 p.onClick → g0(view,url,index,z,z)
 * → (旧架构) b0.a → PbFragment.Pb / NewSubPbActivity$u.a / FoldCommentActivity$v.a
 * → (新架构 PageBrowser) sz7.m7 → szd.m7
 * 两条架构的 meme 分支最终都发 CustomMessage(2002001, EmotionDetailActivityConfig)
 * 弹原生详情层。
 *
 * 单点拦 g0 的理由:
 * - TbRichTextView 是未混淆类(com.baidu.tbadk.widget.richText), g0 是 dex 真名
 *   (dex_methods.js 取证), 形状 (View,String,int,boolean,boolean) 三版本唯一:
 *   23010/22155/2215 均 TbRichTextView.java:2805/2815/2815 `public final void g0(...)`;
 * - 覆盖旧三入口+新 PageBrowser(szd)+未来新增入口, 无需逐个钩混淆内部类
 *   (PbFragment.Pb 这类方法名逐版本漂移: 23010=Pb / 2215=Ib);
 * - before-hook 跳过原方法 = b0.a 与 sz7.m7 都不执行, 两架构的弹层出口一并短路。
 *
 * == 表情识别(tag 资源 id 轮换链, 候选表新名置首) ==
 * 表情信息存 view tag, tag 的 id 资源无真名(arsc 混淆, getIdentifier 不可用),
 * 数值逐版本轮换。两类表情 tag:
 * - 野表情(meme): 0x7f0923d2(23.1.1.0 wld) → 0x7f092695(23.0.1.0) → 0x7f092665(22.15.5.0) → 0x7f092651(22.15.1.1),
 *   值 TbRichTextMemeInfo(类名未混淆), pic_url 在 memeInfo.pic_url;
 * - AI 表情: 0x7f0923d1(23.1.1.0 wld) → 0x7f092694(23.0.1.0) → 0x7f092664(22.15.5.0) → 0x7f092650(22.15.1.1),
 *   值 TbRichTextImageInfo(类名未混淆, getScheme 三版本同形)。宿主对它走
 *   AI scheme 分支 → UrlManager.dealOneLink(scheme) → H5 表情面板
 *   (TBWebContainerActivity, 带"加料"按钮)——2026-12-23 上机探针实证: 带 GIF
 *   角标的野表情实际挂的是 AI tag 而非 meme tag, 宿主把它归入 AI 分支。
 * 按候选 id 逐个 getTag 后用 instanceof(未混淆类)形状校验——同名异义的 tag
 * 靠 instanceof 排除, id 落空只损失该版本识别(自然降级回原生弹层), 不会误伤
 * 其它视图。
 *
 * == 启动形态 ==
 * 与宿主普通图分支(PbFragment.Pb 9808-9822 行)同款: 反射构造
 * ImageViewerConfig.Builder().setData([pic_url]).setIndex(0).setIsShowAd(false)
 * .setNeedBroadCaset(false).bulid(activity) → CustomMessage(2010000, config) →
 * MessageManager.getInstance().sendMessage。Builder 方法名/构造/IntentConfig
 * 三版本一致(实测回核); is_data_valid 由 ImageViewerConfig 构造器按 data 非空
 * 自动置位, 登录态/转场 extras 也由宿主构造器补齐, 模块无需复刻。
 * 单图打开无左右滑动(表情不参与楼层图片序列), 符合预期。
 *
 * 失败路径: 识别不出表情(无 tag/候选 id 全落空/ URL 空)原样放行回原生弹层,
 * 拉起查看器失败也只丢本次替换, 均单点 runCatching 隔离。
 */
class EmoImageViewer : XposedContext(), IHooker {

    override fun key(): String {
        return "emo_image_viewer"
    }

    override fun hook() {
        hookBeforeMethod(
            findClass("com.baidu.tbadk.widget.richText.TbRichTextView"),
            "g0",
            View::class.java, String::class.java, Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
        ) { param ->
            // 高频路径(每次点图): 先做最廉价的判型再进识别, 无 view 直接放行
            val view = param.args[0] as? View ?: return@hookBeforeMethod
            if (!openViewerForEmotion(view, param.args[1] as? String)) {
                return@hookBeforeMethod
            }
            // 短路 g0: b0.a(旧架构三入口)与 sz7.m7(新 PageBrowser)都不再执行,
            // 原生 EmotionDetailActivity 弹层与 AI 表情 scheme 分支一并跳过。
            // 必须用 setResult 而非 param.result 赋值: 后者只写字段不置 returnEarly,
            // 原方法照常执行(2026-12-23 上机实证: 查看器与原生面板同时弹出)
            param.setResult(null)
        }
    }

    /**
     * 识别 view 是否携带表情 tag(野表情 meme 或 AI 表情)并拉起大图查看器。
     * @return true = 已接管(调用方须短路原方法); false = 放行原生链路。
     */
    private fun openViewerForEmotion(view: View, argUrl: String?): Boolean {
        // 先走野表情 meme tag: 命中即用 memeInfo.pic_url(原图/动图 URL)
        runCatching {
            val memeInfoClass = findClass(MEME_INFO_CLASS)
            for (tagId in MEME_TAG_ID_CANDIDATES) {
                val tag = view.getTag(tagId)
                if (memeInfoClass.isInstance(tag)) {
                    val url = XposedHelpers.getObjectField(
                        XposedHelpers.getObjectField(tag, "memeInfo"), "pic_url"
                    ) as? String
                    if (!url.isNullOrEmpty()) return launchViewerOrFalse(url)
                    return false
                }
            }
        }
        // 再走 AI 表情 tag: TbRichTextImageInfo, g0 的 str 参数即原图 URL
        // (2026-12-23 上机探针实证: argUrl 为完整 w=1080 原图 webp 地址)。
        // AI tag 无 scheme 时宿主也不弹表情面板, 放行
        runCatching {
            val imageInfoClass = findClass(IMAGE_INFO_CLASS)
            for (tagId in AI_TAG_ID_CANDIDATES) {
                val tag = view.getTag(tagId)
                if (imageInfoClass.isInstance(tag)) {
                    val scheme = XposedHelpers.callMethod(tag, "getScheme") as? String
                    if (scheme.isNullOrEmpty() || argUrl.isNullOrEmpty()) return false
                    return launchViewerOrFalse(argUrl)
                }
            }
        }
        return false
    }

    /** @return true = 查看器已拉起(或已确认交给宿主总线); false = 回退原生弹层 */
    private fun launchViewerOrFalse(url: String): Boolean {
        return runCatching { launchImageViewer(url) }
            .onFailure { logBoth("EmoImageViewer: 拉起大图查看器失败 $it") }
            .getOrDefault(false)
    }

    private fun launchImageViewer(url: String): Boolean {
        // 页面 Activity: TB 页面上下文, 与宿主 PbFragment 分支取值一致。
        // 取不到前台页面(后台/异常态)时无法构造 config, 回退原生链路
        val activity = currentActivityOrNull() ?: return false
        // Builder 是 ImageViewerConfig 的真嵌套类(jadx: public static final class
        // Builder), 反射名必须 $ 形式——写点号形式 findClass 抛 ClassNotFoundError
        // 被空 catch 吞掉、钩点静默失效(tbclient Builder 前科, AGENTS.md 工序第 5 条)
        val builder = findClass("$IMAGE_VIEWER_CONFIG\$Builder")
            .getDeclaredConstructor().newInstance()
        // 23.1.1.0 Builder.Q 将 a/b/k/l 分别写入 url/index/is_show_ad/need_broadcast。
        val compact = builder.javaClass.declaredMethods.any {
            it.name == "Q" && it.returnType.name == IMAGE_VIEWER_CONFIG &&
                it.parameterTypes.singleOrNull() == android.content.Context::class.java
        }
        XposedHelpers.callMethod(builder, if (compact) "U" else "setData", arrayListOf(url))
        XposedHelpers.callMethod(builder, if (compact) "a0" else "setIndex", 0)
        XposedHelpers.callMethod(builder, if (compact) "i0" else "setIsShowAd", false)
        XposedHelpers.callMethod(builder, if (compact) "l0" else "setNeedBroadCaset", false)
        val config = XposedHelpers.callMethod(builder, if (compact) "Q" else "bulid", activity)
        val message = findClass(CUSTOM_MESSAGE_CLASS)
            .getDeclaredConstructor(Int::class.javaPrimitiveType, Any::class.java)
            .newInstance(2010000, config)
        val manager = XposedHelpers.callStaticMethod(
            findClass(MESSAGE_MANAGER_CLASS), "getInstance"
        )
        // sendMessage 返回 true 才算接管成功: 总线拒绝(如 2010000 无注册路由,
        // 版本漂移)时回退原生弹层, 避免点击无响应
        val sent = XposedHelpers.callMethod(manager, "sendMessage", message) as? Boolean ?: false
        return sent
    }

    private fun currentActivityOrNull(): android.app.Activity? = getCurrentActivity()

    private companion object {
        // tbclient.MemeInfo 的包装类: 未混淆类, 三版本同包同类(实测回核)
        private const val MEME_INFO_CLASS = "com.baidu.tbadk.widget.richText.TbRichTextMemeInfo"
        // AI 表情信息包装类: 未混淆类, getScheme() 三版本同形(实测回核)
        private const val IMAGE_INFO_CLASS = "com.baidu.tbadk.widget.richText.TbRichTextImageInfo"
        private const val IMAGE_VIEWER_CONFIG = "com.baidu.tbadk.core.atomData.ImageViewerConfig"
        private const val CUSTOM_MESSAGE_CLASS = "com.baidu.adp.framework.message.CustomMessage"
        private const val MESSAGE_MANAGER_CLASS = "com.baidu.adp.framework.MessageManager"

        // 野表情 meme tag id 轮换链(候选表新名置首, 旧名保序):
        // 0x7f092695=23.0.1.0(jadx_23010origin PbFragment.java:9748)
        // 0x7f092665=22.15.5.0(jadx_22155origin PbFragment.java:9592)
        // 0x7f092651=22.15.1.1(jadx_2215origin PbFragment.java:8643)
        private val MEME_TAG_ID_CANDIDATES = intArrayOf(
            0x7f0923d2, 0x7f092695, 0x7f092665, 0x7f092651
        )

        // AI 表情 tag id 轮换链(候选表新名置首, 旧名保序):
        // 0x7f092694=23.0.1.0(jadx_23010origin PbFragment.java:9758)
        // 0x7f092664=22.15.5.0(jadx_22155origin PbFragment.java 同款分支)
        // 0x7f092650=22.15.1.1(jadx_2215origin PbFragment.java 同款分支)
        private val AI_TAG_ID_CANDIDATES = intArrayOf(
            0x7f0923d1, 0x7f092694, 0x7f092664, 0x7f092650
        )
    }
}
