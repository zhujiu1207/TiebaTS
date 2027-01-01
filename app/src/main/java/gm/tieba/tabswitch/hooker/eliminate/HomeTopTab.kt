package gm.tieba.tabswitch.hooker.eliminate

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.Preferences.getBoolean
import gm.tieba.tabswitch.dao.Preferences.getStringSet
import gm.tieba.tabswitch.dao.Preferences.putBoolean
import gm.tieba.tabswitch.dao.Preferences.putStringSet
import gm.tieba.tabswitch.dao.Preferences.remove
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.logBoth
import gm.tieba.tabswitch.util.dipToPx
import gm.tieba.tabswitch.util.fixAlertDialogWidth
import gm.tieba.tabswitch.util.getDialogTheme
import gm.tieba.tabswitch.widget.Switch
import gm.tieba.tabswitch.widget.TbToast
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

private const val TAB_TYPE_FOLLOW = 0
private const val TAB_TYPE_RECOMMEND = 1
private const val FOLLOW_TAB_NAME = "关注"

internal class HomeTab(val value: Any, val type: Int, val name: String?)

internal fun visibleHomeTabs(
    entries: List<HomeTab>, hidden: Set<String>, createFollow: () -> Any?
): List<HomeTab> {
    // 三版条目的 f() 均把负类型、空名称视为无效，不能将这些项算作保留页。
    val valid = entries.filter { it.type >= 0 && !it.name.isNullOrEmpty() }
    if (valid.isEmpty()) return emptyList()
    val hideFollow = FOLLOW_TAB_NAME in hidden
    val visible = valid.filterNotTo(ArrayList()) {
        it.name in hidden || (hideFollow && it.type == TAB_TYPE_FOLLOW)
    }
    if (!hideFollow && valid.none { it.type == TAB_TYPE_FOLLOW }) {
        createFollow()?.let { follow ->
            val anchor = visible.indexOfFirst { it.type == TAB_TYPE_RECOMMEND }
            visible.add(anchor + 1, HomeTab(follow, TAB_TYPE_FOLLOW, FOLLOW_TAB_NAME))
        }
    }
    // 导入旧名单或服务端缩减频道后可能全部命中，保留宿主原条目及其完整配置。
    if (visible.isEmpty()) {
        visible.add(valid.firstOrNull { it.type == TAB_TYPE_RECOMMEND } ?: valid.first())
    }
    return visible
}

// 23.1.1.0 的 NewScrollFragmentAdapter 初始化用 xkb.k() 生成的列表，
// O/Z 通过 xkb.i() 对比签名和重建页面。两处必须执行同一过滤，旧版只需 i()。
// 直播Tab此前删不掉的根因即数据源 c() 会在缺失时强制补插直播, 数据/视图层删除均无法根治。
// 22.11 默认不带关注Tab, 关闭态时在此注入原生关注页(由适配器建 ConcernFragment)。
// 隐藏直播/有料/关注/三角洲/S16 等已合并为"隐藏顶部Tab"(home_top_tab_hide):
// tab 名称随宿主热更新轮换, 硬编码开关名必然漂移, 改为设置弹窗实时列出当前
// Tab栏条目勾选, 按展示名称集合过滤; 名称热更后旧集合失配即失效, 重开弹窗
// 重新勾选即可。
// 数据源与条目类名随宿主版本混淆轮换, 按方法返回类型/字段布局探测候选:
// 22.12.1.0 实测命中 t1b/bp6(22.12 的 j0b 无 List 型 i()、uo6 无字段布局,
// 均被探测排除), 22.13.1.1 起数据源轮换为 q1b
// (方法布局与 22.12 的 t1b 完全同构, i() 返回 List), 条目轮换为 lp6(字段布局
// 与旧 bp6 一致: int a / int i / String b / String c); 22.14.1.0 起数据源
// 轮换为 h3b(方法布局与 22.13 的 q1b 完全同构, 连 i() 所在行号都一致),
// 条目轮换为 mp6(字段布局同旧 lp6); 22.15.1.1 起数据源轮换为 i4b
// (i() 返回 List<fq6>, 方法布局与 22.14 的 h3b 完全同构), 条目轮换为 fq6
// (字段布局同旧 mp6); 22.15.5.0 起数据源轮换为 oeb(方法布局同构
// len=10752, 差异仅条目类型名 fq6→iq6 共 37 处): a(int,String,String,boolean)/b(List,String,String,boolean)/
// c(List)/i() 返回 List<jadx 层 i() 体未反编译, 但 dex 层方法表含 i, 反射签名
// 可取>), 条目轮换为 iq6(字段布局同旧 fq6:
// int a/String b/String c/.../int i, 被 NewHomeTabBarLayout/NewScrollFragment-
// Adapter 引用); 23.0.0.2 起数据源轮换为 rhb(方法布局与 oeb 同构,
// a/b/c/d/e/f/g/h/i/j/k 与 oeb 逐一同构, i() 返回 List<qq6>, jadx 层 i() 体
// 反编译失败但反射签名可取), 条目轮换为 qq6(字段布局同旧 iq6:
// int a/String b/String c/.../int i, i(JSONObject) 逐字段解析同构);
// 22.15.5.0 的 oeb 在 23.0.0.2 已同名异义为首页卡片适配器, 无 List 型 i(),
// iq6 同名异义字段布局不符, 均被形状校验自动排除;
// (顶栏背景配置, 无 i() 返回 List), 22.14 的 q1b 是同名异义页面类
// (extends es<a1b>, 无 i() 返回 List), 22.15 的 h3b 是同名异义接口、
// mp6 是 scheme 白名单工具类, 22.15.5.0 的 i4b 是同名异义 Service tab 管理
// 类(List<String> b(), 无 List 型 i())、fq6 同名异义(long a 开头的表情组类,
// 字段布局不符自动排除), 返回类型校验自动排除。
// 探测失败自动回退旧名, 排在最前的新名命中后条目类取同代候选
class HomeTopTab : XposedContext(), IHooker {

    override fun key(): String {
        return "home_top_tab"
    }

    // 分项开关缓存: 每次读取顶栏数据时最多实时读 2 个 SP;
    // 缓存后热路径只剩一次 ConcurrentHashMap 读, 变更经偏好监听失效,
    // 设置页改动仍即时生效
    private val sSwitchCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val sPrefsListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            sSwitchCache.clear()
        }

    private fun switch(key: String): Boolean {
        sSwitchCache[key]?.let { return it }
        val enabled = getBoolean(key)
        sSwitchCache[key] = enabled
        return enabled
    }

    override fun hook() {
        // SP 内部弱引用持有监听器, 属性强引用防 GC 后缓存永不失效
        try {
            gm.tieba.tabswitch.dao.Preferences.registerOnSharedPreferenceChangeListener(sPrefsListener)
        } catch (ignored: Throwable) {
        }
        val source = runCatching { resolveTabListSource() }.getOrElse {
            logBoth("HomeTopTab: 数据源解析失败 -- $it")
            return
        }
        hookSafely("HomeTopTab", "初始化") {
            source.isAccessible = true
            registerTabSource(source)
            sTabListMethod = source
        }
        if (source.declaringClass.name == "com.baidu.tieba.xkb") {
            hookSafely("HomeTopTab", "缓存刷新") {
                val cache = source.declaringClass.getDeclaredMethod("i")
                check(!Modifier.isStatic(cache.modifiers) && cache.returnType == List::class.java)
                registerTabSource(cache)
            }
        }
    }

    private fun registerTabSource(method: Method) {
        val firstRead = AtomicBoolean(true)
        hookAfterMethod(method) { param ->
            sTabSourceRef = WeakReference(param.thisObject)
            // i() 用 null 表示缓存未就绪，不能把它变成只有关注的有效更新。
            val tabs = param.result as? List<*> ?: return@hookAfterMethod
            if (tabs.isEmpty()) return@hookAfterMethod
            val hidden = if (switch("home_top_tab_hide")) {
                getStringSet("home_top_tab_hide_names")
            } else {
                emptySet()
            }
            // 只读一次条目字段，在副本上过滤，避免修改宿主缓存。
            val entries = runCatching {
                tabs.filterNotNull().map { item ->
                    val type = XposedHelpers.getIntField(item, "a")
                    val name = XposedHelpers.getObjectField(item, "b") as? String
                    HomeTab(item, type, name)
                }
            }.getOrElse {
                logTabFailure("read", it)
                return@hookAfterMethod
            }
            val visible = visibleHomeTabs(entries, hidden) {
                runCatching { createFollowTab() }.onFailure { logTabFailure("inject_follow", it) }.getOrNull()
            }
            if (visible.isEmpty()) return@hookAfterMethod
            sTabNamesSnapshot = visible.mapNotNull { it.name }.distinct()
            param.result = visible.mapTo(ArrayList()) { it.value }
            if (firstRead.compareAndSet(true, false)) {
                logBoth("HomeTopTab: ${method.declaringClass.simpleName}.${method.name} 顶栏 ${tabs.size} → ${visible.size}")
            }
        }
    }

    private fun logTabFailure(tag: String, error: Throwable) {
        if (sTabOpFailLogged.compareAndSet(false, true)) {
            logBoth("HomeTopTab: [$tag] 失败 -- $error")
        }
    }

    // 23.1.1.0 xkb.l() 将 k() 的结果写入列表。i() 仅读缓存，缺省标签走不到它。
    // 同名类的无参 i() 可能被挪用为其他返回类型, 按返回类型区分
    // (22.13 的 t1b 同名类、22.15 的 h3b 同名接口即因此被排除)
    private fun resolveTabListSource(): Method {
        for (name in listOf(
            "com.baidu.tieba.xkb", "com.baidu.tieba.rhb", "com.baidu.tieba.oeb", "com.baidu.tieba.i4b",
            "com.baidu.tieba.h3b", "com.baidu.tieba.q1b", "com.baidu.tieba.t1b",
            "com.baidu.tieba.j0b"
        )) {
            val clazz = runCatching { findClass(name) }.getOrNull() ?: continue
            val methodName = if (name == "com.baidu.tieba.xkb") "k" else "i"
            val source = clazz.declaredMethods.singleOrNull { method ->
                method.name == methodName && !Modifier.isStatic(method.modifiers) && method.parameterTypes.isEmpty() &&
                    method.returnType == java.util.List::class.java
            } ?: continue
            mEntryClass = resolveEntryClass(name)
            return source
        }
        throw ClassNotFoundException("home_top_tab: no tab list source found")
    }

    // 条目类与数据源同代: 数据源选定后取同代候选并校验字段布局
    // (22.12 的 uo6 只剩 String a, 22.13 的 t1b 无字段布局, 布局不符时被跳过;
    //  22.13 的条目为 lp6, 与 22.12 的 bp6 同代对应; 22.14 的条目为 mp6,
    //  与 22.13 的 lp6 同代对应; 22.15 的条目为 fq6, 与 22.14 的 mp6 同代对应,
    //  22.15 的 mp6 已同名异义为 scheme 白名单工具类, 字段布局不符自动跳过;
    //  22.15.5.0 的条目为 iq6, 与 22.15.1.1 的 fq6 同代对应, 22.15.5.0 的
    //  fq6 已同名异义为表情组数据类(long a), 布局不符自动跳过;
    //  23.0.0.2 的条目为 qq6, 与 22.15.5.0 的 iq6 同代对应, 23.0.0.2 的
    //  iq6 已同名异义, 布局不符自动跳过)
    private fun resolveEntryClass(sourceName: String): String {
        val entryCandidates = when (sourceName) {
            "com.baidu.tieba.t1b" -> listOf("com.baidu.tieba.bp6", "com.baidu.tieba.uo6")
            "com.baidu.tieba.q1b" -> listOf("com.baidu.tieba.lp6", "com.baidu.tieba.bp6", "com.baidu.tieba.uo6")
            "com.baidu.tieba.h3b" -> listOf("com.baidu.tieba.mp6", "com.baidu.tieba.lp6", "com.baidu.tieba.bp6")
            "com.baidu.tieba.i4b" -> listOf("com.baidu.tieba.fq6", "com.baidu.tieba.mp6", "com.baidu.tieba.lp6")
            "com.baidu.tieba.oeb" -> listOf("com.baidu.tieba.iq6", "com.baidu.tieba.fq6", "com.baidu.tieba.mp6", "com.baidu.tieba.lp6")
            "com.baidu.tieba.xkb" -> listOf("com.baidu.tieba.xr6")
            "com.baidu.tieba.rhb" -> listOf("com.baidu.tieba.qq6", "com.baidu.tieba.iq6", "com.baidu.tieba.fq6", "com.baidu.tieba.mp6", "com.baidu.tieba.lp6")
            else -> listOf("com.baidu.tieba.uo6", "com.baidu.tieba.bp6")
        }
        for (name in entryCandidates) {
            val clazz = runCatching { findClass(name) }.getOrNull() ?: continue
            val fields = runCatching { clazz.declaredFields.associate { it.name to it.type } }.getOrNull()
                ?: continue
            if (fields["a"] == Int::class.javaPrimitiveType &&
                fields["i"] == Int::class.javaPrimitiveType &&
                fields["b"] == String::class.java &&
                fields["c"] == String::class.java
            ) {
                return name
            }
        }
        throw ClassNotFoundException("home_top_tab: no tab entry class found")
    }

    private fun createFollowTab(): Any {
        val follow = XposedHelpers.newInstance(findClass(mEntryClass))
        XposedHelpers.setIntField(follow, "a", TAB_TYPE_FOLLOW)
        XposedHelpers.setObjectField(follow, "b", FOLLOW_TAB_NAME)
        XposedHelpers.setObjectField(follow, "c", FOLLOW_TAB_CODE)
        XposedHelpers.setIntField(follow, "i", 1)
        return follow
    }

    private var mEntryClass: String = "com.baidu.tieba.qq6"

    companion object {
        // Tab 操作首次失败日志标志: 数据源读取回调高频触发, 逐次落盘会刷屏
        private val sTabOpFailLogged = AtomicBoolean(false)

        // 当前Tab栏条目名快照: 数据源回调每次以最终列表(含注入的关注)刷新,
        // 供实时扫描失败时兜底展示
        @Volatile
        private var sTabNamesSnapshot: List<String> = emptyList()

        // 弹窗实时扫描用: 数据源实例弱引用(hook 回调捕获)与列表方法引用(hook 注册时解析)
        @Volatile
        private var sTabSourceRef: WeakReference<Any>? = null
        @Volatile
        private var sTabListMethod: Method? = null

        private const val FOLLOW_TAB_CODE = "concern"
        private const val LIVE_TAB_NAME = "直播"

        // 视图层兜底判定(HomeTopBar 在旧版数据层解析失败时隐藏直播Tab的唯一依据):
        // 合并开关开启且选中"直播"; 旧分项键 hide_live 已迁移清理, 但 HomeTopBar
        // 仍保留 getBoolean("hide_live") 读取以兼容迁移未执行的异常态(见其字段注释),
        // 本判定不读该键——两处口径不同是有意为之
        fun isLiveNameSelected(): Boolean =
            getBoolean("home_top_tab_hide") &&
                getStringSet("home_top_tab_hide_names").contains(LIVE_TAB_NAME)

        // 配置弹窗: 与"低配模式"同款(模块 Switch 行 + 保存/取消)。
        // 标签会随热更新变化。打开弹窗时在主线程重读，避免和首页刷新并发操作宿主集合。
        fun showConfigDialog(activity: Activity, onSaved: (Boolean) -> Unit) {
            activity.runOnUiThread {
                val tabs = scanTabNames()
                // 扫描期间设置页可能已退出, 弹窗挂在失效窗口上会崩宿主
                if (activity.isFinishing ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed)
                ) {
                    return@runOnUiThread
                }
                showTabListDialog(activity, tabs, onSaved)
            }
        }

        // 实时扫描Tab栏: 反射调用数据源实例的列表方法。该调用会再次经过本 hooker 的
        // after 钩子, 返回的是最终列表(含注入的关注)并顺带刷新快照
        private fun scanTabNames(): List<String> {
            val source = sTabSourceRef?.get() ?: return currentTabNames()
            val method = sTabListMethod ?: return currentTabNames()
            val fresh = runCatching {
                @Suppress("UNCHECKED_CAST")
                val result = method.invoke(source) as? List<Any?>
                result?.mapNotNull { item ->
                    item?.let { XposedHelpers.getObjectField(it, "b") as? String }
                        ?.takeIf { it.isNotEmpty() }
                }?.let { LinkedHashSet(it).toList() }
            }.getOrNull()
            return if (fresh.isNullOrEmpty()) currentTabNames() else fresh
        }

        private fun currentTabNames(): List<String> = sTabNamesSnapshot

        private fun showTabListDialog(activity: Activity, tabs: List<String>, onSaved: (Boolean) -> Unit) {
            if (tabs.isEmpty()) {
                TbToast.showTbToast("暂未获取到Tab栏数据，请先回到首页再试", TbToast.LENGTH_SHORT)
                return
            }
            val saved = getStringSet("home_top_tab_hide_names")
            val switchByName = LinkedHashMap<String, Switch>()
            val listLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            listLayout.addView(TextView(activity).apply {
                text = "当前Tab栏共 ${tabs.size} 个，打开要隐藏的Tab"
                textSize = 13f
                setPaddingRelative(
                    dipToPx(activity, 12f), dipToPx(activity, 4f), dipToPx(activity, 20f), dipToPx(activity, 8f)
                )
            })
            tabs.forEach { name ->
                val switch = Switch().apply {
                    if (name in saved) turnOn() else turnOff()
                }
                switchByName[name] = switch
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dipToPx(activity, 48f)
                    setPaddingRelative(dipToPx(activity, 12f), 0, dipToPx(activity, 20f), 0)
                }
                row.addView(TextView(activity).apply {
                    text = name
                    textSize = 16f
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                })
                row.addView(
                    switch.bdSwitch, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
                listLayout.addView(row)
            }

            val alert = AlertDialog.Builder(activity, getDialogTheme(getContext()))
                .setTitle("隐藏顶部Tab")
                .setView(listLayout)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null)
                .create()
            alert.setOnShowListener {
                // 正向按钮点击置空后重挂, 避免未校验时系统默认直接 dismiss
                alert.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val selected = switchByName.filterValues { it.isOn() }.keys.toSet()
                    if (selected.size == switchByName.size) {
                        TbToast.showTbToast("请至少保留一个顶部Tab", TbToast.LENGTH_SHORT)
                        return@setOnClickListener
                    }
                    if (selected.isNotEmpty()) {
                        putStringSet("home_top_tab_hide_names", selected)
                        putBoolean("home_top_tab_hide", true)
                    } else {
                        remove("home_top_tab_hide_names")
                        putBoolean("home_top_tab_hide", false)
                    }
                    alert.dismiss()
                    // 数据层过滤经偏好监听即时生效, 主键视觉随保存结果同步
                    onSaved(selected.isNotEmpty())
                }
            }
            alert.show()
            fixAlertDialogWidth(alert)
        }
    }
}
