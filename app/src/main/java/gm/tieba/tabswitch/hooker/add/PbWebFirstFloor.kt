package gm.tieba.tabswitch.hooker.add

import android.content.SharedPreferences
import android.net.Uri
import android.view.View
import android.webkit.WebView
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.Preferences
import gm.tieba.tabswitch.dao.Preferences.getBoolean
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.logBoth
import gm.tieba.tabswitch.util.getAssetFileContent
import java.util.WeakHashMap

// 三版 LegacyHeaderBusinessKt 均可用 PbCommonWebViewService 替换原生首楼。
// 求助帖和带 AI 标记的帖子可共用这一页面，按实际页面分流，避免依赖标签文案。
class PbWebFirstFloor : XposedContext(), IHooker {
    override fun key() = "pb_web_first_floor"

    private fun isFirstFloor(url: String?): Boolean {
        val uri = Uri.parse(url ?: return false)
        if (uri.host != "tieba.baidu.com") return false
        return when (uri.path?.trimEnd('/')) {
            "/mo/q/hybrid-main-pb/pb", "/mo/q/hybrid-main-pb/pb/hybrid" -> true
            else -> false
        }
    }

    private fun refresh(web: WebView, script: String) {
        runCatching {
            if (!isFirstFloor(web.url)) return
            val font = getBoolean(CustomFontSize.KEY_SWITCH)
            val title = if (font) CustomFontSize.scaleOf(CustomFontSize.KEY_TITLE_SCALE) else 100
            val body = if (font) CustomFontSize.scaleOf(CustomFontSize.KEY_FIRST_SCALE) else 100
            val hide = getBoolean("hide_pb_interact_bar")
            web.evaluateJavascript("($script)($title,$body,$hide)", null)
        }.onFailure { logBoth("PbWebFirstFloor: 刷新失败 -- $it") }
    }

    // 预加载池取出页面时可能只换 Context，不再触发 onPageFinished。
    // 已挂载页面随偏好更新，离屏预加载页面等到挂载时再读配置。
    private val pages = WeakHashMap<WebView, Boolean>()
    private lateinit var preferenceListener: SharedPreferences.OnSharedPreferenceChangeListener

    override fun hook() {
        val script = getAssetFileContent("PbWebFirstFloor.js") ?: return logBoth("PbWebFirstFloor: 脚本读取失败")
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (view is WebView) refresh(view, script)
            }

            override fun onViewDetachedFromWindow(view: View) = Unit
        }
        preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                null, CustomFontSize.KEY_SWITCH, CustomFontSize.KEY_TITLE_SCALE,
                CustomFontSize.KEY_FIRST_SCALE, "hide_pb_interact_bar" -> {
                    for (web in pages.keys) if (web.isAttachedToWindow) refresh(web, script)
                }
            }
        }
        runCatching { Preferences.registerOnSharedPreferenceChangeListener(preferenceListener) }
            .onFailure { logBoth("PbWebFirstFloor: 监听偏好失败 -- $it") }
        runCatching {
            // 与楼中楼共用回调代理。预加载时 WebView 的 Context 可能尚未绑定 PbActivity。
            hookAfterMethod(
                "com.baidu.tieba.browser.TbWebView\$a", "onPageFinished",
                WebView::class.java, String::class.java
            ) { param ->
                val web = param.args[0] as? WebView ?: return@hookAfterMethod
                if (!isFirstFloor(param.args[1] as? String)) {
                    if (pages.remove(web) != null) web.removeOnAttachStateChangeListener(attachListener)
                    return@hookAfterMethod
                }
                if (pages.put(web, true) == null) web.addOnAttachStateChangeListener(attachListener)
                refresh(web, script)
            }
        }.onFailure { logBoth("PbWebFirstFloor: 注册失败 -- $it") }
    }
}
