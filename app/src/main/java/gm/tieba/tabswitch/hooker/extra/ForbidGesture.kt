package gm.tieba.tabswitch.hooker.extra

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.MotionEvent
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.AcRules.findRule
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hooker.Obfuscated
import gm.tieba.tabswitch.hooker.deobfuscation.Matcher
import gm.tieba.tabswitch.hooker.deobfuscation.ResMatcher
import gm.tieba.tabswitch.hooker.deobfuscation.SmaliMatcher
import gm.tieba.tabswitch.util.Logger
import gm.tieba.tabswitch.util.getObjectField
import gm.tieba.tabswitch.util.getR
import org.luckypray.dexkit.query.matchers.ClassMatcher
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

// 仅用于手势专属 void 入口。before 中直接写 result 字段为 null 不会置位 returnEarly。
internal fun blockPostGesture(method: Method, tag: String) {
    require(method.returnType == Void.TYPE) { "手势入口返回类型变化: $method" }
    val logged = AtomicBoolean()
    XposedContext.hookBeforeMethod(method) { param ->
        param.setResult(null)
        if (logged.compareAndSet(false, true)) Logger.log("ForbidGesture: 已拦截 $tag")
    }
}

internal fun blockBooleanGesture(method: Method, tag: String) {
    require(method.returnType == Boolean::class.javaPrimitiveType) { "手势入口返回类型变化: $method" }
    val logged = AtomicBoolean()
    XposedContext.hookBeforeMethod(method) { param ->
        param.setResult(true)
        if (logged.compareAndSet(false, true)) Logger.log("ForbidGesture: 已拦截 $tag")
    }
}

private fun isPostActivityContext(context: Context?): Boolean {
    val postActivities = setOf(
        "com.baidu.tieba.pb.pb.main.PbActivity",
        "com.baidu.tieba.pb.pb.sub.NewSubPbActivity",
        "com.baidu.tieba.pb.pb.foldcomment.FoldCommentActivity",
        "com.baidu.tieba.pb.pb.main.PbCommentFloatActivity"
    )
    var current = context
    repeat(8) {
        if (current?.javaClass?.name in postActivities) return true
        current = (current as? ContextWrapper)?.baseContext
    }
    return false
}

class ForbidGesture : XposedContext(), IHooker, Obfuscated {

    override fun key(): String {
        return "forbid_gesture"
    }

    override fun matchers(): List<Matcher> {
        // 资源缺失时 getR 返回 0 而非抛错: ResMatcher(0) 会把宿主内所有使用常量 0
        // 的方法写成规则并批量改写返回值, 引发难定位的大面积功能错乱。
        // 版本漂移时宁可本功能失效也不误伤, 跳过该 matcher
        val resId = getR("drawable", "icon_word_t_size")
        val resMatchers = if (resId != 0) {
            listOf<Matcher>(ResMatcher(resId.toLong(), "forbid_gesture"))
        } else {
            Logger.log("ForbidGesture: icon_word_t_size 资源不存在, 跳过字号 matcher")
            emptyList()
        }
        return resMatchers + listOf(
            SmaliMatcher("Ljava/lang/Math;->sqrt(D)D").apply {
                classMatcher = ClassMatcher.create().className("com.baidu.tbadk.widget.DragImageView")
            }
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun hook() {
        // 横滑独立于字号规则库和视频帖 Fragment，任一版式缺失时仍注册其余入口。
        hookSafely("ForbidGesture", "PageBrowser 横滑") {
            // 三版均由此 setter 写入 UP 分支读取的回调 (23.0.1.0 为 F，两版 22.15 为 E)。
            // 用宿主参数类型名筛选，避免模块 R8 重命名 Function0 后类对象不匹配。
            val clazz = findClass("com.baidu.tieba.pb.pagebrowser.ui.PageBrowserRecyclerView")
            val setter = clazz.declaredMethods.single {
                it.name == "setOnLeftDragListener" && !it.isSynthetic &&
                    it.parameterTypes.singleOrNull()?.name == "kotlin.jvm.functions.Function0"
            }
            blockPostGesture(setter, "PageBrowser 左滑进吧监听器安装")
        }
        // 旧版式的 UP 分支也只读 setter 写入的监听器。阻止安装即可，无需每次 DOWN 反射清空。
        // 三版单参接口依次为 wte / poe / sce。
        for (name in listOf(
            "com.baidu.tieba.pb.pb.main.PbLandscapeListView",
            "com.baidu.tieba.pb.pb.main.PbLandscapeRecyclerView"
        )) {
            hookSafely("ForbidGesture", name) {
                val clazz = findClass(name)
                val setter = clazz.declaredMethods.single {
                    it.name == "setListViewDragListener" && !it.isSynthetic &&
                        it.parameterTypes.singleOrNull()?.isInterface == true
                }
                blockPostGesture(setter, "${clazz.simpleName} 横滑监听器安装")
            }
        }

        // 帖子页右划退出由外层 SwipeBackLayout 处理。只限制 PbActivity，避免影响首页等页面。
        hookSafely("ForbidGesture", "PbActivity 右划退出") {
            val clazz = findClass("com.baidu.adp.widget.SwipeBackLayout")
            val method = clazz.getDeclaredMethod("onInterceptTouchEvent", MotionEvent::class.java)
            val logged = AtomicBoolean()
            hookBeforeMethod(method) { param ->
                val context = (param.thisObject as? android.view.View)?.context
                if (isPostActivityContext(context)) {
                    param.setResult(false)
                    if (logged.compareAndSet(false, true)) {
                        Logger.log("ForbidGesture: 已拦截帖子右划退出")
                    }
                }
            }
        }

        // 帖子页点赞控件的长按回调在安装阶段绑定。阻止绑定比拦回调更窄，避免误伤其他页面的点赞控件。
        hookSafely("ForbidGesture", "帖子点赞长按监听器") {
            val clazz = findClass("com.baidu.tbadk.core.view.AgreeView")
            val method = clazz.declaredMethods.single {
                it.name == "setAgreeLongClickListener" && !it.isSynthetic &&
                    it.parameterTypes.singleOrNull()?.isInterface == true
            }
            hookBeforeMethod(method) { param ->
                val context = (param.thisObject as? android.view.View)?.context
                if (isPostActivityContext(context)) {
                    param.setResult(null)
                    Logger.log("ForbidGesture: 已拦截帖子点赞长按")
                }
            }
        }

        // 新版帖子页的双击点赞由原生楼层 GestureDetector 直接投递 und.a，绕过 H5 通知监听器。
        for (name in listOf(
            "com.baidu.tieba.pb.pagebrowser.comment.floor.CommentFloorView" + 36.toChar() + "gestureDetector" + 36.toChar() + "2" + 36.toChar() + "a",
            "com.baidu.tieba.pb.pagebrowser.comment.floor.content.CommentFloorContentView" + 36.toChar() + "gestureDetector" + 36.toChar() + "2" + 36.toChar() + "a"
        )) {
            hookSafely("ForbidGesture", name) {
                val clazz = findClass(name)
                val method = clazz.getDeclaredMethod("onDoubleTap", MotionEvent::class.java)
                blockBooleanGesture(method, "帖子楼层双击点赞")
            }
        }

        // 帖子字号
        // findRule 回调内的注册逐条隔离: 单条规则签名漂移抛 NoSuchMethodError 时
        // 只损失该条, 不中断 findRule 循环与其后的视频帖字号注册
        findRule(matchers()) { matcher, clazz, method ->
            runCatching {
                when (matcher) {
                    // 按返回类型安全化: replace null 遇基本类型返回值会在宿主调用点拆箱 NPE
                    "forbid_gesture" -> hookReplaceMethod(clazz, method) { param ->
                        safeZeroValueFor((param.method as java.lang.reflect.Method).returnType)
                    }
                    // 保留原返回值类型(Host 版本漂移时可能是 Double/Int), 避免硬 as Float 的 CCE
                    "Ljava/lang/Math;->sqrt(D)D" -> hookAfterMethod(clazz, method, Bitmap::class.java) { param ->
                        when (val result = param.result) {
                            is Float -> param.result = result * 3f
                            is Double -> param.result = result * 3.0
                            is Int -> param.result = result * 3
                            is Long -> param.result = result * 3L
                        }
                    }
                    // 显式空分支: runCatching 的 lambda 以 when 为返回值时必须穷尽
                    else -> {}
                }
            }.onFailure {
                Logger.log("ForbidGesture: 规则[$matcher] 注册失败 -- $it")
            }
        }

        // 视频帖字号
        hookAfterMethod("com.baidu.tieba.pb.videopb.fragment.DetailInfoAndReplyFragment",
            "onCreateView", LayoutInflater::class.java, ViewGroup::class.java, Bundle::class.java) { param ->
            val recyclerView = getObjectField(
                param.thisObject,
                "com.baidu.adp.widget.ListView.BdTypeRecyclerView"
            ) as? ViewGroup
            recyclerView?.setOnTouchListener { _, _ -> false }
        }
    }
}
