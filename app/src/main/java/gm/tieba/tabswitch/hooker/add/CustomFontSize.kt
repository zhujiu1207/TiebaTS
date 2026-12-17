package gm.tieba.tabswitch.hooker.add

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.bridge.XC_MethodHook
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.dao.FontScale
import gm.tieba.tabswitch.dao.Preferences.getBoolean
import gm.tieba.tabswitch.dao.Preferences.getInt
import gm.tieba.tabswitch.dao.Preferences.putBoolean
import gm.tieba.tabswitch.dao.Preferences.putInt
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.logBoth
import gm.tieba.tabswitch.util.dipToPx
import gm.tieba.tabswitch.util.fixAlertDialogWidth
import gm.tieba.tabswitch.util.getDialogTheme
import gm.tieba.tabswitch.util.isLightMode
import gm.tieba.tabswitch.widget.TbToast
import gm.tieba.tabswitch.widget.TbToast.Companion.showTbToast
import java.lang.reflect.Method

/**
 * 帖子内标题/正文/回复/楼中楼字体大小自定义。
 *
 * 字号管线（22.15.5.0 实证，22.15.1.1 / 22.14.1.0 同路径核对通过）：
 * 原生文本字号集中在两条链上：
 * 1. 首楼正文链：jfe.c()（22.15.1.1=i4e.c / 22.14=c3e.c，同型轮换，内部
 *    e() ? dimen(首楼专用字号资源) : TbConfig.getContentSize()）。调用方全
 *    工程仅 PbFirstFloorViewHolder 构造与首楼 adapter（m0e/ppd/nod）——
 *    正文滑条精确命中首楼，不波及回复。
 * 2. 回复链：TbConfig.getContentSize()。调用方（18 个消费点，全工程 grep
 *    三版本核对）全部位于 pb 包的楼层文本铺排（TbRichTextView 的布局策略
 *    g 字段）——回复滑条命中楼层文本。
 *
 * 楼中楼语义（按用户口径）：楼中楼滑条只管「查看全部回复」打开的二级窗口
 * （NewSubPbActivity 的 H5 浮层 WebView），页内楼中楼预览保持宿主默认——
 * 页内预览与回复楼层同走 getContentSize 链，宿主本就同字号，不再单独缩放。
 * H5 窗口是 WebView 承载（lde.i() new TbWebView，SubPbLatestSort 注 JS 的
 * 同一 WebView），原生 TbConfig 钩子够不到。钩 TbWebView.loadUrl(String)
 * after（三版本 1500/1500/1487 行同构）：按 context 基链判定宿主 Activity
 * 为 NewSubPbActivity 时（SubPbLatestSort 同款判定范式），对内层 WebView
 * （getInnerWebView，三版本同在）设 textZoom=缩放百分比——与宿主自身 H5
 * 字号机制（k63/o63 的 setTextZoom(rv3.h())，86~121）同 API 同语义。
 * 必须用 after 而非 before：loadUrl 内部才完成内层 WebView 创建（首载时
 * D(getContext, str) 建 MonitorWebView），before 时 getInnerWebView 仍为
 * null。textZoom 是百分比缩放（100=默认），一次设置对整页 H5 文本生效；
 * WebView 每次浮层打开都重建（lde.i new），新值即时生效。
 *
 * 正文链防双重缩放（审查轮修正）：非灰测用户 jfe.c() 内部走
 * TbConfig.getContentSize()（已被回复钩缩放），正文 after 若再乘 FIRST 会
 * 叠加成 orig×REPLY×FIRST。after 回调内反射调 e()（isPbFirstFloorStyleNew-
 * Test，三版本同名同形）区分分支：e()=true（dimen 分支，未含回复缩放）乘
 * FIRST；e()=false（内层已乘 REPLY）先除 REPLY 抵消再乘 FIRST。
 *
 * 全部钩点目标为未混淆类（TbConfig/TbWebView）或三版本形状同构的混淆类
 * （jfe→i4e→c3e 与 v3e→ysd→wrd 轮换，方法布局逐行一致），单点注册失败降级
 * 留痕。
 *
 * 职责边界（审查补记）：toast_widen 钩点（BdUtilHelper.showToast 加宽）是
 * 基建级全局行为而非字体缩放，挂在本 hooker 下是复用"主开关+配置弹窗"的
 * 注册门与激活键——主开关关闭时回调首行即 return（宿主原样），语义上等价
 * 于未挂钩。若未来出现独立于字体设置的加宽需求，先拆独立 hooker 再动此处。
 */
class CustomFontSize : XposedContext(), IHooker {

    override fun key(): String {
        return "custom_font_size"
    }

    override fun hook() {
        // 字号链钩点：after 改写返回值（dimen 像素 int）。关闭或比例=100 时
        // 不触碰 param.result，宿主原值直通（回调零额外开销）。
        hookSafely(key(), "first_floor_size") {
            hookFirstFloorHelper()
        }
        hookSafely(key(), "reply_size") {
            hookAfterMethod(
                "com.baidu.tbadk.TbConfig", "getContentSize"
            ) { param -> scaleResult(param, KEY_REPLY_SCALE) }
        }

        // 楼中楼二级窗口（H5）：TbWebView.loadUrl before 设 textZoom。
        hookSafely(key(), "lzl_hybrid_textzoom") {
            hookAfterMethod(
                "com.baidu.tieba.browser.TbWebView", "loadUrl", String::class.java
            ) { param -> applySubPbTextZoom(param.thisObject) }
        }

        // 宿主 toast 加宽（保存提示两行文案完整显示）：宿主 toast 视图宽度按
        // 内容自适应不足时长文案左缘被裁。BdUtilHelper.showToast(String,int,
        // boolean) after（未混淆宿主类，三版本同在）弹出后立刻找内层 TextView
        // 放宽最小宽度与行数。开关关闭时不加宽（全局行为随开关走，语义一致）。
        hookSafely(key(), "toast_widen") {
            hookAfterMethod(
                "com.baidu.adp.lib.util.BdUtilHelper", "showToast",
                String::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
            ) { _ -> widenHostToastTextView() }
        }

        hookTitleControllers()
    }

    // 正文链：首楼字号助手类名三版本轮换（jfe→i4e→c3e 同型，方法布局逐行
    // 同构：public static final int c()/e() 无参；23.0.0.2 轮换为 lke,
    // a/b/c/d/e 布局逐字同构, c() 内部仍走 TbConfig.getContentSize();
    // 22.15.5.0 的 jfe 在 23.0.0.2 已消失）。按形状过滤（static int
    // 无参）免疫同名异义，单类失败降级留痕不影响其余候选。
    private fun hookFirstFloorHelper() {
        val helpers = arrayOf(
            "com.baidu.tieba.lke", "com.baidu.tieba.jfe",
            "com.baidu.tieba.i4e", "com.baidu.tieba.c3e"
        )
        helpers.forEach { className ->
            runCatching {
                val clazz = findClass(className)
                var hooked = 0
                clazz.declaredMethods.filter { m ->
                    m.name == "c" && m.parameterTypes.isEmpty() &&
                        m.returnType == Int::class.javaPrimitiveType &&
                        java.lang.reflect.Modifier.isStatic(m.modifiers)
                }.forEach { m ->
                    hookAfterMethod(m) { param ->
                        scaleFirstFloorResult(param, className)
                    }
                    hooked++
                }
                if (hooked > 0) {
                    logBoth("CustomFontSize: 首楼字号助手[$className] 命中 $hooked 个")
                }
            }.onFailure { logBoth("CustomFontSize: [$className] 探测跳过 -- $it") }
        }
    }

    // 标题字号：标题控制器类名三版本轮换（v3e→ysd→wrd 同型，方法布局逐行
    // 同构；23.0.0.2 轮换为 u8e, g() 标题构建在 224 行、体内 lke.b()/lke.d()
    // 与 v3e:224 的 jfe.b()/jfe.d() 逐字同构, EMManager.setTextSize 链全同位;
    // 22.15.5.0 的 v3e 在 23.0.0.2 已消失）、内部类 b（字号变化消息回调）同步覆盖。
    // 单类失败降级留痕不影响其余候选。
    //
    // 23.0.0.2 重设路径（2026-12-17 用户反馈标题失效后反编译定位）：u8e 新增
    // 无参 i()（u8e.java:266, EMManager.from(d).setTextSize(lke.b()) 重设宿主
    // 默认字号），由 PbFragment 注册的 2001315 监听器经 r6e.x4() 调用
    // （PbFragment.java:7194 → r6e.java:10947）——x4 是宿主字号/页面重设链
    // （PbListView.O(tbfontsize33)+各组件重设），22.15.5.0 及更早版本无此
    // 无参 i()（v3e 的 i 是 i(BdTypeRecyclerView) 移除 header，签名不同），
    // g()/b.onMessage 两钩点都拦不住这条链，after g() 设置的缩放被 i() 覆盖。
    // 修复：无参 void i() 存在时补挂 after（回调里 d 非空、刚被宿主重设为
    // 默认值，重新按档位缩放）；旧版无此方法自动跳过，兼容窗口内两代行为一致。
    private fun hookTitleControllers() {
        val controllers = arrayOf(
            "com.baidu.tieba.u8e", "com.baidu.tieba.v3e",
            "com.baidu.tieba.ysd", "com.baidu.tieba.wrd"
        )
        controllers.forEach { className ->
            runCatching {
                val clazz = findClass(className)
                var hooked = 0
                // g(): 标题视图构建入口（public void 无参，按名 hookAllMethods +
                // 形状过滤免疫同名异义）
                clazz.declaredMethods.filter { m ->
                    m.name == "g" && m.parameterTypes.isEmpty() &&
                        m.returnType == Void.TYPE &&
                        !java.lang.reflect.Modifier.isStatic(m.modifiers)
                }.forEach { m ->
                    hookAfterMethod(m) { param ->
                        applyTitleStyle(param.thisObject)
                    }
                    hooked++
                }
                // 无参 void i(): 23.0.0.2 新增的标题字号重设入口（宿主 2001315
                // 消息链调用），after 重新缩放。按"无参+void+非静态"形状探测,
                // 旧版同名 i(BdTypeRecyclerView) 双参方法不命中, 自动跳过
                clazz.declaredMethods.filter { m ->
                    m.name == "i" && m.parameterTypes.isEmpty() &&
                        m.returnType == Void.TYPE &&
                        !java.lang.reflect.Modifier.isStatic(m.modifiers)
                }.forEach { m ->
                    hookAfterMethod(m) { param ->
                        applyTitleStyle(param.thisObject)
                    }
                    hooked++
                }
                // 内部类 b.onMessage: 字号变化消息回调（v3e$b 三版本同构，
                // 持有外部实例字段 a）。回调里 EMManager.setTextSize 重设宿主
                // 默认值，after 覆盖为自定义态。
                runCatching {
                    val innerB = findClass("$className\$b")
                    val messageClass =
                        findClass("com.baidu.adp.framework.message.CustomResponsedMessage")
                    innerB.declaredMethods.filter { m ->
                        m.name == "onMessage" && m.parameterTypes.size == 1 &&
                            m.parameterTypes[0] == messageClass
                    }.forEach { m ->
                        hookAfterMethod(m) { param ->
                            val outer = XposedHelpers.getObjectField(param.thisObject, "a")
                            applyTitleStyle(outer)
                        }
                        hooked++
                    }
                }.onFailure { logBoth("CustomFontSize: [$className\$b] 回调钩点跳过 -- $it") }
                if (hooked > 0) {
                    logBoth("CustomFontSize: 标题控制器[$className] 命中 $hooked 个")
                }
            }.onFailure { logBoth("CustomFontSize: [$className] 探测跳过 -- $it") }
        }
    }

    companion object {
        /** 主开关偏好键（hooker 激活门，同时是设置页行键）。 */
        const val KEY_SWITCH = "custom_font_size"

        /** 标题字号缩放百分比（100=宿主默认）。 */
        const val KEY_TITLE_SCALE = "custom_font_title_scale"

        /** 首楼正文字号缩放百分比。 */
        const val KEY_FIRST_SCALE = "custom_font_first_scale"

        /** 回复字号缩放百分比。 */
        const val KEY_REPLY_SCALE = "custom_font_reply_scale"

        /** 楼中楼二级窗口（H5）文本缩放百分比。 */
        const val KEY_LZL_SCALE = "custom_font_lzl_scale"

        /** 缩放档位边界（%），与设置弹窗滑条一致。 */
        const val SCALE_MIN = FontScale.MIN
        const val SCALE_MAX = FontScale.MAX
        const val SCALE_DEFAULT = FontScale.DEFAULT

        /** 读缩放档位。 */
        fun scaleOf(key: String): Int = FontScale.normalize(getInt(key, SCALE_DEFAULT).toLong())

        /**
         * after 缩放原生字号链返回值（dimen 像素）。开关关闭或比例=100 时不改
         * result（宿主原值直通）；返回类型异常时不动，不向宿主管线抛异常。
         */
        @JvmStatic
        fun scaleResult(param: XC_MethodHook.MethodHookParam, scaleKey: String) {
            if (!getBoolean(KEY_SWITCH)) return
            val scale = scaleOf(scaleKey)
            if (scale == SCALE_DEFAULT) return
            val original = param.result as? Int ?: return
            // px 级缩放，四舍五入避免累积取整偏小
            param.result = Math.round(original * scale / 100f)
        }

        /**
         * 首楼正文缩放（防双重缩放，23.0.0.2 三分支修正）：助手类 c() 的分支
         * 结构随版本演进：
         * - 22.x（jfe/i4e/c3e）：两分支 = e() ? dimen : TbConfig.getContentSize()；
         * - 23.0.0.2（lke）新增最外层灰测分支（lke.java:85）：TbFontScaleUtil.
         *   isEnabled()（=UbsABTestHelper.isFontSizeOptTest，宿主全局字号缩放灰测）
         *   命中时走 scaleTextSize/scaleTextSizeByDimen（按系统字号比例缩放常量/
         *   dimen，【不经过 TbConfig.getContentSize()】），仅灰测未命中才落旧两分支。
         * "某些帖子正文失效"即 isEnabled 命中的会话：模块原按 e() 二分——e()=false
         * 一律按"内层已乘 REPLY"口径先除后乘，而灰测分支原始值未含 REPLY，除以
         * REPLY 再乘 FIRST 得到错误字号（FIRST=200/REPLY=100 时被放大 2 倍后只
         * 乘 2 倍→4 倍；FIRST<REPLY 时反向变小）。
         * 修正：反射调 TbFontScaleUtil.isEnabled()（23.0.0.2 新增的灰测工具类，
         * 22.15.5.0/22.15.1.1/22.14.1.0 三版 dex 层 NOT-FOUND 实锤 ABSENT——
         * 旧版无灰测分支，findClass 失败走 getOrDefault(false) 恰好落旧 e() 二分
         * 口径，行为正确）先分灰测内外；灰测内(未含REPLY)直接乘 FIRST，灰测外
         * 再按 e() 二分保持旧口径。isEnabled 反射失败按 false（绝大多数用户非
         * 灰测）保守处理。
         *
         * Method 对象缓存（审查轮修正）：isEnabled/e 的反射查找每次回调都做，
         * 首楼列表渲染是热路径——两个 Method 按 helperClass 缓存（isEnabled 是
         * 静态无参查找结果恒定；e 依赖 helperClass 类名），**值**每次调用现取
         * （isEnabled 是宿主灰测开关，运行时可变，不可缓存值）。
         */
        @JvmStatic
        fun scaleFirstFloorResult(param: XC_MethodHook.MethodHookParam, helperClass: String) {
            if (!getBoolean(KEY_SWITCH)) return
            val first = scaleOf(KEY_FIRST_SCALE)
            val reply = scaleOf(KEY_REPLY_SCALE)
            val original = param.result as? Int ?: return
            if (first == SCALE_DEFAULT && reply == SCALE_DEFAULT) return
            val fontScaleEnabled = runCatching {
                sIsEnabledMethod?.invoke(null) as Boolean
            }.getOrDefault(false)
            val hitNew = if (fontScaleEnabled) {
                // 灰测分支原始值未经回复链（与旧 dimen 分支同口径），直接乘 FIRST
                true
            } else {
                runCatching {
                    eMethod(helperClass)?.invoke(null) as Boolean
                }.getOrDefault(false)
            }
            param.result = if (hitNew) {
                // dimen/灰测分支：原始值未经回复链缩放
                Math.round(original * first / 100f)
            } else {
                // 内层已乘 REPLY：抵消后换乘 FIRST（reply=0 不可能，scaleOf 下限 50）
                Math.round(original * first.toFloat() / reply)
            }
        }

        // isEnabled 反射 Method 缓存（23.0.0.2 新增类, 旧版 ABSENT; null=查找
        // 失败也定格, 不再重试；值每次调用现取）
        private val sIsEnabledMethod: Method? by lazy {
            runCatching {
                val util = findClass("com.baidu.tbadk.core.util.TbFontScaleUtil")
                val m = util.getDeclaredMethod("isEnabled")
                m.isAccessible = true
                m
            }.getOrNull()
        }

        // e() 反射 Method 按 helperClass 缓存（同 helper 类查找结果恒定；
        // null=查找失败也缓存, 免疫漂移类的反复查找开销）
        private val sEMethods = HashMap<String, Method?>()

        private fun eMethod(helperClass: String): Method? = synchronized(sEMethods) {
            if (sEMethods.containsKey(helperClass)) {
                sEMethods[helperClass]
            } else {
                val resolved = runCatching {
                    val helper = findClass(helperClass)
                    val e = helper.getDeclaredMethod("e")
                    e.isAccessible = true
                    e
                }.getOrNull()
                sEMethods[helperClass] = resolved
                resolved
            }
        }

        /**
         * 楼中楼二级窗口 textZoom：TbWebView.loadUrl after。仅当宿主 Activity
         * 为 NewSubPbActivity（楼中楼浮层，SubPbLatestSort 同款 context 基链
         * 判定）时，对内层 WebView 设 textZoom=楼中楼档位。首页等其他 H5 页
         * 的 TbWebView 不受影响；档位=100 或开关关闭时不动。
         * after 而非 before：loadUrl 内部 this.d 才完成创建（首载时
         * D(getContext, str) 建内层 WebView），before 时 getInnerWebView 可
         * 能仍为 null。
         */
        @JvmStatic
        fun applySubPbTextZoom(tbWebView: Any?) {
            if (tbWebView == null) return
            if (!getBoolean(KEY_SWITCH)) return
            val scale = scaleOf(KEY_LZL_SCALE)
            if (scale == SCALE_DEFAULT) return
            val context = (tbWebView as? android.view.View)?.context ?: return
            var ctx: Context? = context
            var match = false
            while (ctx != null) {
                if (ctx.javaClass.name == "com.baidu.tieba.pb.pb.sub.NewSubPbActivity") {
                    match = true
                    break
                }
                ctx = (ctx as? ContextWrapper)?.baseContext
            }
            if (!match) return
            val inner = XposedHelpers.callMethod(tbWebView, "getInnerWebView") as? WebView ?: return
            // textZoom 即百分比（100=默认），与宿主 H5 字号机制同 API
            inner.settings.textZoom = scale
        }

        /**
         * 宿主 toast 加宽（审查轮新增）：BdUtilHelper.showToast after。反射取
         * BdUtilHelper.mToast（Toast 实例，showToast 内已创建并 show）的 view，
         * 递归找其中 TextView 放宽 minLines/maxLines 与最小宽度。视图未就绪
         * （系统路径或重建中）时静默跳过——提示仍能显示，只是宽度回落宿主默认。
         * 加宽上限 = 屏宽 - 40dp 边距，toast 仍整体居中（宿主 setGravity(17)），
         * 不会向右溢出遮挡页面内容。
         */
        @JvmStatic
        fun widenHostToastTextView() {
            if (!getBoolean(KEY_SWITCH)) return
            runCatching {
                val helper = findClass("com.baidu.adp.lib.util.BdUtilHelper")
                val toast = XposedHelpers.getStaticObjectField(helper, "mToast")
                    as? android.widget.Toast ?: return
                // @Suppress("DEPRECATION"): Toast.getView() 仅编译期标注 deprecated,
                // 宿主 showToast 内部自建 Toast 并 setView(自定义视图), 无替代 API
                // 能拿到该视图
                @Suppress("DEPRECATION")
                val view = toast.view ?: return
                val maxWidth = runCatching {
                    val dm = getContext().resources.displayMetrics
                    // 屏宽 - 120dp: 两侧各留 60dp 余量。逐轮实测收敛: 40/60/80dp
                    // 时右缘仍压到页面箭头, 120dp 后 toast 宽度回到文本实际宽度
                    // 附近, 不再遮挡页面内容
                    dm.widthPixels - dipToPx(getContext(), 120f)
                }.getOrDefault(0)
                if (maxWidth <= 0) return
                collectTextViews(view).forEach { tv ->
                    tv.maxLines = Int.MAX_VALUE
                    if (maxWidth > tv.minWidth) tv.minWidth = maxWidth
                    tv.requestLayout()
                }
            }
        }

        // 递归收集视图树中的 TextView（toast 内层结构随宿主版本/系统版本变化，
        // 不硬编码控件 id）
        private fun collectTextViews(root: android.view.View): List<TextView> {
            val result = ArrayList<TextView>(2)
            if (root is TextView) {
                result.add(root)
                return result
            }
            if (root is android.view.ViewGroup) {
                for (i in 0 until root.childCount) {
                    result.addAll(collectTextViews(root.getChildAt(i)))
                }
            }
            return result
        }

        /**
         * 标题视图重设：字号按 KEY_TITLE_SCALE 缩放。入参为标题控制器实例
         * （v3e/ysd/wrd），标题 TextView 字段 d（三版本同名同型）；视图未构建
         * （d==null）或默认档时跳过。字号基于当前 textSize（宿主刚设置的 px
         * 值）缩放，与宿主 dimen 变化自然叠加。
         */
        @JvmStatic
        fun applyTitleStyle(controller: Any?) {
            if (controller == null) return
            if (!getBoolean(KEY_SWITCH)) return
            val view = XposedHelpers.getObjectField(controller, "d") as? TextView ?: return
            val scale = scaleOf(KEY_TITLE_SCALE)
            if (scale != SCALE_DEFAULT) {
                view.setTextSize(TypedValue.COMPLEX_UNIT_PX, view.textSize * scale / 100f)
            }
        }

        // ================================================================ 配置弹窗
        // 滑条条目表: key/标签, 顺序即弹窗展示顺序(标题/正文/回复/楼中楼)。
        // 正文走首楼专用字号助手(jfe/i4e/c3e.c), 回复走 getContentSize;
        // 楼中楼条目管二级窗口(H5 textZoom), 页内预览保持宿主默认
        private val SCALE_ITEMS = listOf(
            KEY_TITLE_SCALE to "帖子标题",
            KEY_FIRST_SCALE to "正文",
            KEY_REPLY_SCALE to "回复",
            KEY_LZL_SCALE to "楼中楼"
        )

        // 配置弹窗: 字号滑条(50%~200%)+标签行内嵌数值输入框。条目标签
        // ("帖子标题：152%")的数字部分是 EditText, 与滑条双向实时联动(无需
        // 回车): 输入合法值(50~200)逐键驱动滑条到该位置, 滑条拖动反向同步
        // 输入框——保存逻辑只读滑条 progress, 输入框非法/中间态输入静默跳过
        // (不落盘不改滑条, 滑条仍保持上次合法值)。保存时统一落盘; 字号钩子
        // 回调实时读偏好, 重新渲染的楼层即按新值生效(已渲染楼层滑动回收重建后
        // 生效); 首次开启主开关需重启贴吧(hooker 注册门)
        fun showConfigDialog(activity: android.app.Activity, onSaved: (Boolean) -> Unit) {
            val wasOn = getBoolean(KEY_SWITCH)
            val isLight = isLightMode(getContext())
            val listLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                // 上下留白对齐低配模式弹窗节奏(标题/按钮不贴行)
                setPadding(0, dipToPx(activity, 8f), 0, dipToPx(activity, 8f))
            }

            // 条目行: 标签文本+数字输入框+“%”后缀 同一行, 滑条在其下, 顺序与
            // SCALE_ITEMS 一致。输入框宽约 44dp 居中数字, 深色模式显式白字
            // (EditText 不走宿主皮肤系统)
            val seekBars = ArrayList<SeekBar>(SCALE_ITEMS.size)
            SCALE_ITEMS.forEach { (key, label) ->
                val labelRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                labelRow.addView(TextView(activity).apply {
                    textSize = 14f
                    text = "$label："
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                // 双向实时联动哨兵: 滑条回写输入框会再触发 TextWatcher, 置位期
                // 直接放行, 防止 percent↔progress 往返改写死循环(数值本就相等,
                // 语义无害但徒增回调)
                var syncing = false
                val input = EditText(activity).apply {
                    setText(scaleOf(key).toString())
                    inputType = InputType.TYPE_CLASS_NUMBER
                    // 单行数字, 长度限制=3 位(上限 200), 非法值不落盘
                    filters = arrayOf(android.text.InputFilter.LengthFilter(3))
                    if (!isLight) {
                        setTextColor(Color.WHITE)
                        setHintTextColor(Color.GRAY)
                    }
                    gravity = Gravity.CENTER
                    textSize = 14f
                    // 去掉默认下划线背景, 视觉融入标签行(深浅模式通用)
                    background = null
                    minWidth = dipToPx(activity, 44f)
                    setPadding(0, 0, 0, 0)
                }
                val seek = SeekBar(activity).apply {
                    max = SCALE_MAX - SCALE_MIN
                    progress = scaleOf(key) - SCALE_MIN
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                            val percent = SCALE_MIN + value
                            // 拖动时仅当输入框有差异才回写, 避免打断正在输入的内容
                            if (input.text.toString() != percent.toString()) {
                                syncing = true
                                input.setText(percent.toString())
                                syncing = false
                            }
                        }

                        override fun onStartTrackingTouch(bar: SeekBar) {}
                        override fun onStopTrackingTouch(bar: SeekBar) {}
                    })
                }
                // 输入实时驱动滑条: 每次文本变化即解析, 合法值(50~200)立即同步
                // progress; 非法/越界/中间态(如输入 "1" 准备继续输 "15")只跳过
                // 不同步, 不改写文本不打断输入——滑条保持上次合法值, 保存只读
                // progress 所以非法残留天然不落盘
                input.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        if (syncing) return
                        val percent = s?.toString()?.toIntOrNull() ?: return
                        if (percent in SCALE_MIN..SCALE_MAX) {
                            syncing = true
                            seek.progress = percent - SCALE_MIN
                            syncing = false
                        }
                    }
                })
                labelRow.addView(input)
                labelRow.addView(TextView(activity).apply {
                    textSize = 14f
                    text = "%"
                })
                seekBars.add(seek)
                // 行级 margin(水平 24dp+顶距 6dp): 行内子控件不带 margin,
                // 由 gravity CENTER_VERTICAL 统一垂直居中——margin 加在单个
                // 子控件上会把该控件挤出居中线(标签被压低, 2026-12-17 前科)
                listLayout.addView(labelRow, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(dipToPx(activity, 24f), dipToPx(activity, 6f), dipToPx(activity, 24f), 0) })
                listLayout.addView(seek, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(dipToPx(activity, 24f), 0, dipToPx(activity, 24f), 0) })
            }

            val alert = android.app.AlertDialog.Builder(activity, getDialogTheme(getContext()))
                // 标题 = 能力边界说明(用户指定): 弹窗即以"注意事项"为标题, 滑条
                // 内容紧随其下
                .setTitle("注意：对疑似含AI内容帖子无效")
                .setView(listLayout)
                .setNegativeButton(activity.getString(android.R.string.cancel), null)
                .setPositiveButton(activity.getString(android.R.string.ok), null)
                .create()
            alert.setOnShowListener {
                // 正向按钮点击置空后重挂, 避免未校验时系统默认直接 dismiss
                alert.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    SCALE_ITEMS.forEachIndexed { index, (key, _) ->
                        putInt(key, SCALE_MIN + seekBars[index].progress)
                    }
                    putBoolean(KEY_SWITCH, true)
                    alert.dismiss()
                    // 主键从关到开: 本进程 hooker 可能未注册, 字号钩子未必生效。
                    // 保存提示只报保存结果(能力边界说明已在弹窗内展示, 不重复)
                    val tip = if (!wasOn) {
                        "已保存，如未生效请重启贴吧"
                    } else {
                        "已保存，重新进入帖子页后生效"
                    }
                    showTbToast(tip, TbToast.LENGTH_LONG)
                    onSaved(true)
                }
            }
            alert.show()
            fixAlertDialogWidth(alert)
        }
    }
}
