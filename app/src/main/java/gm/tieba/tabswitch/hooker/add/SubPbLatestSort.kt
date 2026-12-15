package gm.tieba.tabswitch.hooker.add

import android.content.Context
import android.content.ContextWrapper
import android.webkit.WebView
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.Preferences.getString
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.util.getAssetFileContent

/**
 * 楼中楼时间排序更改
 *
 * 楼中楼浮层(NewSubPbActivity, H5 hybrid)原生有"热门/最早"两个排序按钮.
 * 通过向楼中楼 WebView 注入 JS: 把"热门"改名为"最早"、"最早"改名为"最晚",
 * 并拦截两个 tab 的点击, 改为对 Vue 组件的 lzlList 本地按时间排序
 * (保留首条槽位): "最早"升序、"最晚"降序(模块功能, 不走 H5 原生升序重载),
 * 瞬时生效; 开关开启后默认按设置选定的排序显示并高亮对应 tab
 * (默认序存 sub_pb_latest_sort_default, 设置页开启开关时弹二级弹窗选择).
 * 排序引发的重渲染会重建 tab 行并还原激活态, 脚本以首次改名时快照的
 * 原生激活/未激活 class 为准, 由 MutationObserver + 轮询持续对齐样式.
 */
class SubPbLatestSort : XposedContext(), IHooker {

    override fun key(): String {
        return "sub_pb_latest_sort"
    }

    override fun hook() {
        val jsScript = getAssetFileContent("SubPbLatestSort.js") ?: return
        // 钩 TbWebView 的实际回调代理而非 WebViewClient 基类: 宿主代理会转发
        // 到业务 WebViewClient, 后者覆写 onPageFinished 时未必调用 super。
        // 在代理回调完成后注入, 避免只钩基类而漏掉覆写实现。
        hookAfterMethod(
            "com.baidu.tieba.browser.TbWebView\$a",
            "onPageFinished", WebView::class.java, String::class.java
        ) { param ->
            val webView = param.args[0] as? WebView ?: return@hookAfterMethod
            // 仅楼中楼页面注入: WebView 的 context 可能被 ContextWrapper
            // 包装(hybrid 容器常用 MutableContextWrapper), 需遍历基链判断
            var ctx: Context? = webView.context
            var match = false
            while (ctx != null) {
                if (ctx.javaClass.name == "com.baidu.tieba.pb.pb.sub.NewSubPbActivity") {
                    match = true
                    break
                }
                ctx = (ctx as? ContextWrapper)?.baseContext
            }
            if (match) {
                // 默认序前置赋值再注入脚本: JS 以 window.__TS_DEFAULT_TAB__ 为
                // selectedTab 初值('early'/'latest', 变量缺失时脚本自身兜底 early)。
                // 不做字符串拼接进脚本体——脚本内容只读一次常驻, 默认序是运行态值
                webView.evaluateJavascript(
                    "window.__TS_DEFAULT_TAB__=" +
                        (if (getString("sub_pb_latest_sort_default") == "latest") "'latest'" else "'early'") + ";",
                    null
                )
                webView.evaluateJavascript(jsScript, null)
            }
        }
    }
}
