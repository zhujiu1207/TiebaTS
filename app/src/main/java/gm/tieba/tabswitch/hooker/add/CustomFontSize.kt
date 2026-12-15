package gm.tieba.tabswitch.hooker.add

import android.content.Context
import android.content.ContextWrapper
import android.util.TypedValue
import android.view.Gravity
import android.webkit.WebView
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
import gm.tieba.tabswitch.widget.TbToast
import gm.tieba.tabswitch.widget.TbToast.Companion.showTbToast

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
    // 同构：public static final int c()/e() 无参）。按形状过滤（static int
    // 无参）免疫同名异义，单类失败降级留痕不影响其余候选。
    private fun hookFirstFloorHelper() {
        val helpers = arrayOf("com.baidu.tieba.jfe", "com.baidu.tieba.i4e", "com.baidu.tieba.c3e")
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
    // 同构），内部类 b（字号变化消息回调）同步覆盖。单类失败降级留痕
    // 不影响其余候选。
    private fun hookTitleControllers() {
        val controllers = arrayOf("com.baidu.tieba.v3e", "com.baidu.tieba.ysd", "com.baidu.tieba.wrd")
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
         * 首楼正文缩放（防双重缩放，审查轮修正）：jfe.c() 在非灰测用户上内部
         * 走 TbConfig.getContentSize()（已被回复钩乘 REPLY），after 再乘 FIRST
         * 会叠加成 orig×REPLY×FIRST。反射调 e()（isPbFirstFloorStyleNewTest，
         * 三版本同名同形 static boolean）区分分支：
         * - e()=true（dimen 分支）：result 未含回复缩放，乘 FIRST；
         * - e()=false（内层已乘 REPLY）：先除 REPLY 抵消再乘 FIRST。
         * e() 反射失败（漂移）时按 e()=false 口径保守处理——绝大多数用户非
         * 灰测，且回复滑条=100 时两种口径等价。
         */
        @JvmStatic
        fun scaleFirstFloorResult(param: XC_MethodHook.MethodHookParam, helperClass: String) {
            if (!getBoolean(KEY_SWITCH)) return
            val first = scaleOf(KEY_FIRST_SCALE)
            val reply = scaleOf(KEY_REPLY_SCALE)
            val original = param.result as? Int ?: return
            if (first == SCALE_DEFAULT && reply == SCALE_DEFAULT) return
            val hitNew = runCatching {
                val helper = findClass(helperClass)
                val e = helper.getDeclaredMethod("e")
                e.isAccessible = true
                e.invoke(null) as Boolean
            }.getOrDefault(false)
            param.result = if (hitNew) {
                // dimen 分支：原始值未经回复链缩放
                Math.round(original * first / 100f)
            } else {
                // 内层已乘 REPLY：抵消后换乘 FIRST（reply=0 不可能，scaleOf 下限 50）
                Math.round(original * first.toFloat() / reply)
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

        // 配置弹窗: 字号滑条(50%~200%)。保存时统一落盘; 字号钩子回调实时读
        // 偏好, 重新渲染的楼层即按新值生效(已渲染楼层滑动回收重建后生效);
        // 首次开启主开关需重启贴吧(hooker 注册门)
        fun showConfigDialog(activity: android.app.Activity, onSaved: (Boolean) -> Unit) {
            val wasOn = getBoolean(KEY_SWITCH)
            val listLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                // 上下留白对齐低配模式弹窗节奏(标题/按钮不贴行)
                setPadding(0, dipToPx(activity, 8f), 0, dipToPx(activity, 8f))
            }

            // 滑条行: 标签+当前百分比 文本在上, SeekBar 在下, 顺序与 SCALE_ITEMS 一致
            val seekBars = ArrayList<SeekBar>(SCALE_ITEMS.size)
            SCALE_ITEMS.forEach { (key, label) ->
                val valueView = TextView(activity).apply {
                    textSize = 14f
                    text = formatScale(label, scaleOf(key))
                }
                val seek = SeekBar(activity).apply {
                    max = SCALE_MAX - SCALE_MIN
                    progress = scaleOf(key) - SCALE_MIN
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                            valueView.text = formatScale(label, SCALE_MIN + value)
                        }

                        override fun onStartTrackingTouch(bar: SeekBar) {}
                        override fun onStopTrackingTouch(bar: SeekBar) {}
                    })
                }
                seekBars.add(seek)
                listLayout.addView(valueView, LinearLayout.LayoutParams(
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

        private fun formatScale(label: String, scale: Int): String =
            "$label：${scale}%${if (scale == SCALE_DEFAULT) "（默认）" else ""}"
    }
}
