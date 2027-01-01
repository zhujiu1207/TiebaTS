package gm.tieba.tabswitch.hooker.auto

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import gm.tieba.tabswitch.bridge.XC_MethodHook
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.Preferences.getBoolean
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.logBoth
import org.json.JSONObject

class OriginSrc : XposedContext(), IHooker {

    override fun key(): String {
        return "origin_src"
    }

    @SuppressLint("MissingPermission")
    override fun hook() {
        if (getBoolean("origin_src_only_wifi")) {
            // 注册去重: 回调伴随进程生命周期, hook() 重复调用会叠加注册多个
            // 回调实例(网络事件逐个派发, doHook/doUnHook 被重复执行)
            if (!sNetworkCallbackRegistered.compareAndSet(false, true)) return
            try {
                val manager = getContext().getSystemService(ConnectivityManager::class.java)
                    ?: error("无法获取网络服务")
                manager.registerDefaultNetworkCallback(NetworkCallbackImpl())
            } catch (tr: Throwable) {
                sNetworkCallbackRegistered.set(false)
                throw tr
            }
        } else {
            doHook()
        }
    }

    private class NetworkCallbackImpl : NetworkCallback() {
        private val gate = DefaultWifiGate<Network> { enabled ->
            if (enabled) doHook() else doUnHook()
        }

        override fun onAvailable(network: Network) = gate.available(network)

        override fun onLost(network: Network) = gate.lost(network)

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            gate.changed(network, networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        }
    }

    companion object {

        private val unhookList = mutableListOf<XC_MethodHook.Unhook>()
        // NetworkCallback 是否已注册(hook 重复调用去重, 注册后伴随进程生命周期)
        private val sNetworkCallbackRegistered = java.util.concurrent.atomic.AtomicBoolean(false)
        // WiFi 回调运行在系统线程，doHook/doUnHook 需要互斥，避免竞态下重复 hook 或 ConcurrentModificationException。
        // unhookList 的增删必须与 sHooked 判定同锁, 否则网络抖动时 doUnHook 清空列表
        // 与 doHook 的 add 交错, 产生"WiFi 已断钩子仍生效"或反向的错位
        private val sLock = Any()
        private var sHooked = false

        // 钩点首次失败(宿主字段漂移)后永久跳过: 否则每次调用都抛
        // NoSuchFieldError, 被包装层逐条记录, 刷屏且持续付出反射开销
        private val sBrokenHooks = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        private fun guard(key: String, block: () -> Unit) {
            if (sBrokenHooks.contains(key)) return
            try {
                block()
            } catch (t: Throwable) {
                sBrokenHooks.add(key)
                logBoth("OriginSrc: $key 失效降级 -- $t")
            }
        }

        private fun doHook() {
            synchronized(sLock) {
                if (sHooked) return
                // 网络回调(binder 线程)无外层兜底: 注册失败(类/签名漂移)的 Error
                // 若在此抛出会未捕获击穿宿主进程, 且每次 WiFi 状态变化重复触发。
                // 整体与逐点双重防护: 单个钩点漂移只损失自身, 其余照常生效;
                // 全部失败时不置位, 保留网络回调再触发时的重试能力
                fun register(tag: String, body: () -> XC_MethodHook.Unhook) {
                    try {
                        unhookList.add(body())
                    } catch (t: Throwable) {
                        logBoth("OriginSrc: $tag 注册失败(跳过, 其余钩点不受影响) -- $t")
                    }
                }

                register("pb_viewer_url") {
                    // 查看器取图函数: 静态方法 c(PbContent), 按 cdn_src > src >
                    // big_cdn_src > origin_src 的优先级返回查看器主图 URL, 仅被
                    // 查看器数据构建的同文件 a(PostData, int) 调用, 楼层不经过它。
                    // 类名随版本漂移(f7e/kwd/u2e/y4e, 22.15 起为 l8e, 方法名与签名
                    // 22.11-22.15 一致, 已逐一在 jadx 反编译源核对), 这里逐个探测;
                    // findAndHookMethod 按参数类型精确匹配, 类存在但签名漂移时抛异常落到下一个候选
                    val pbContentClass = XposedHelpers.findClass("tbclient.PbContent", sClassLoader)
                    var lastFailure: Throwable? = null
                    for (candidate in PB_VIEWER_URL_CLASS_CANDIDATES) {
                        val clazz = XposedHelpers.findClassIfExists(candidate, sClassLoader)
                            ?: continue
                        try {
                            return@register hookBeforeMethod(
                                clazz, "c", pbContentClass
                            ) { param ->
                                guard("pb_viewer_url") {
                                    // 返回值换成 origin_src 即"点开即原图"。宿主原生
                                    // cdn_src 是服务端预缩放变体(如 whfpf=720,4096;q=80),
                                    // 只适合楼层; 全尺寸原图在查看器加载链上可正常显示
                                    val originSrc =
                                        XposedHelpers.getObjectField(param.args[0], "origin_src")
                                            as? String
                                    if (!originSrc.isNullOrEmpty()) {
                                        param.setResult(originSrc)
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            lastFailure = t
                        }
                    }
                    throw IllegalStateException(
                        "查看器取图函数未定位到(${PB_VIEWER_URL_CLASS_CANDIDATES.joinToString()} 均未命中), 疑似宿主漂移 -- $lastFailure"
                    )
                }

                register("pic_info") {
                    val builderClass = XposedHelpers.findClass(
                        "tbclient.PicInfo\$Builder", sClassLoader
                    )
                    val originPicUrl = XposedHelpers.findField(builderClass, "origin_pic_url")
                    val targets = arrayOf("small_pic_url", "big_pic_url")
                        .map { XposedHelpers.findField(builderClass, it) }
                    hookBeforeMethod(
                        builderClass,
                        "build", Boolean::class.javaPrimitiveType,
                    ) { param ->
                        guard("pic_info") {
                            // origin_pic_url 未下发(部分图源无原图)时置空会弄丢缩略/大图,
                            // 与 pb_viewer_url 钩点一致: 空值跳过覆盖
                            val src = originPicUrl.get(param.thisObject) as? String
                            if (!src.isNullOrEmpty()) {
                                targets.forEach { it.set(param.thisObject, src) }
                            }
                        }
                    }
                }

                register("feed_pic_component") {
                    val builderClass = XposedHelpers.findClass(
                        "tbclient.FeedPicComponent\$Builder", sClassLoader
                    )
                    val schemaField = XposedHelpers.findField(builderClass, "schema")
                    hookBeforeMethod(
                        builderClass,
                        "build", Boolean::class.javaPrimitiveType,
                    ) { param ->
                        // 该 hook 位于信息流解析路径，任何异常都会击穿宿主，整体包裹
                        try {
                            val schema = schemaField.get(param.thisObject) as? String
                            // 廉价预筛: 无 params 参数的 schema 直接跳过 Uri 解析与
                            // JSON 重建(绝大多数 feed 项), 字面量 "params=" 是
                            // query 键的实际存在形态(键不做百分号编码)
                            val paramsJson = schema
                                ?.takeIf { it.contains("params=") }
                                ?.let { Uri.parse(it).getQueryParameter("params") }

                            paramsJson?.let { schemaParams ->
                                try {
                                    val jsonObject = JSONObject(schemaParams)
                                    val pageParams = jsonObject.optJSONObject("pageParams")
                                        ?: return@let
                                    val picDataList = pageParams.optJSONArray("pic_data_list")
                                        ?: return@let
                                    for (i in 0 until picDataList.length()) {
                                        val picData = picDataList.optJSONObject(i) ?: continue
                                        // 缺 origin_pic_url 键时 optString 返回 "", 用它覆盖
                                        // big/small_pic_url 会把图源清成空白, 跳过该条目
                                        val originPicUrl = picData.optString("origin_pic_url")
                                        if (originPicUrl.isEmpty()) continue
                                        picData.put("big_pic_url", originPicUrl)
                                        picData.put("small_pic_url", originPicUrl)
                                        picData.put("is_show_origin_btn", 0)
                                    }
                                    // 保留原 schema 基底与除 params 外的全部 query 参数, 只替换 params。
                                    // Uri.Builder 没有 setQueryParameter, 只能清空 query 后按原参数
                                    // 重建; appendQueryParameter 写回会重新编码, 否则 JSON 内的
                                    // &/+/# 会破坏路由参数
                                    val oldUri = Uri.parse(schema)
                                    val newBuilder = oldUri.buildUpon().query(null)
                                    for (key in LinkedHashSet(oldUri.queryParameterNames)) {
                                        if (key == "params") continue
                                        for (value in oldUri.getQueryParameters(key)) {
                                            newBuilder.appendQueryParameter(key, value)
                                        }
                                    }
                                    newBuilder.appendQueryParameter("params", jsonObject.toString())
                                    schemaField.set(
                                        param.thisObject, newBuilder.build().toString()
                                    )
                                } catch (_: Exception) {
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                }

                register("hide_origin_btn") {
                    // 隐藏长按菜单"查看原图"按钮——随查看原图主开关合并生效, 无独立
                    // 偏好键(2026-12-22 维护者裁决): 功能开启后按钮已是冗余入口
                    // (点它请求的原图与已显示的是同一张), 开启功能即收纳菜单,
                    // 关闭功能按钮自然恢复。
                    // 链路(23.0.1.0 jadx 实证, 三版同构): 弹层按钮文案在
                    // UrlDragImageView.e0() 构建——W() 判 K(mIsShowOrigonButton
                    // && !isBlockedPic && originalUrl 非空) 为真时 a0="查看原图(大小)"
                    // 否则 a0=null; 文案经 h8c.b(int)→ShareDialogConfig.originImgText
                    // 传入弹层构建器 fhf, "if (S != null) 才 add(查看原图)"。
                    // before e0() 把 K.mIsShowOrigonButton 置 false ⇒ W()=false ⇒
                    // a0=null ⇒ 按钮不添加。下载链闭合核对(2026-12-22 审查轮, 全源码
                    // 调用方检索): 点按钮的下载入口 J() 唯一调用方是
                    // MultiImageView.r(int), 而 r(int) 唯一调用方是 h8c.g.onClick
                    // (= dialogDownloadOriginListener, 仅弹层"查看原图"项可达)——
                    // f0()/J() 本身不判 W(), 但入口项随 a0=null 整个不添加, 下载链
                    // 不可达, 无悬空路径。
                    // 形状核对(兼容窗口三版逐字同构, e0()@77185/77134/77134):
                    // com.baidu.tieba 23.0.1.0/22.15.5.0/22.15.1.1 的
                    // UrlDragImageView.e0() 无参 void 无重载(findAndHookMethod
                    // 精确匹配无参版本), K 为 ImageUrlData 字段; ImageUrlData
                    // .mIsShowOrigonButton 为 public boolean(默认构造置 true)。
                    // e0() 在图片加载/下载回调等多处重刷 a0, before 每次都先钉死
                    // 标志位, 宿主后续重调 e0() 不会复活按钮。
                    val urlDragClass = XposedHelpers.findClass(
                        "com.baidu.tbadk.coreExtra.view.UrlDragImageView", sClassLoader
                    )
                    val assistDataClass = XposedHelpers.findClass(
                        "com.baidu.tbadk.coreExtra.view.ImageUrlData", sClassLoader
                    )
                    val showFlag = XposedHelpers.findField(assistDataClass, "mIsShowOrigonButton")
                    // 23.1.1.0 f0() 通过 X() 判断原图按钮；同名 e0() 已改为渲染图片标签。
        val menu = listOf("f0", "e0").firstNotNullOf { name ->
            XposedHelpers.findMethodExactIfExists(urlDragClass, name)?.takeIf { it.returnType == Void.TYPE }
        }
        hookBeforeMethod(menu) { param ->
                        guard("hide_origin_btn") {
                            val assist = XposedHelpers.getObjectField(param.thisObject, "K")
                                as? Any ?: return@guard
                            showFlag.set(assist, false)
                        }
                    }
                }

                // 仅在实际挂上钩子时置位: 保留网络回调再触发时的重试能力
                if (unhookList.isNotEmpty()) {
                    sHooked = true
                }
            }
        }

        private fun doUnHook() {
            synchronized(sLock) {
                if (!sHooked) return
                sHooked = false
                unhookList.forEach { runCatching { it.unhook() } }
                unhookList.clear()
            }
        }
    }
}

internal class DefaultWifiGate<NetworkId : Any>(private val setEnabled: (Boolean) -> Unit) {
    private var current: NetworkId? = null

    fun available(network: NetworkId) {
        if (network == current) return
        current = network
        setEnabled(false)
    }

    fun changed(network: NetworkId, wifi: Boolean, validated: Boolean) {
        if (network == current) setEnabled(wifi && validated)
    }

    fun lost(network: NetworkId) {
        if (network != current) return
        current = null
        setEnabled(false)
    }
}

private val PB_VIEWER_URL_CLASS_CANDIDATES = listOf(
    // 22.11~22.15.1.1 的查看器取图类(仅类名漂移, 22.15=f7e→l8e, a(PostData,int)/
    // c(PbContent) 方法布局逐字同构; 22.15.5.0 轮换为 eke, a(PostData,int)/
    // c(PbContent)/内嵌 b(ArrayList,ArrayList,CHM,int,String) 方法布局同构(方法体
    // 内 PostData 访问器名有漂移 m0/B0/R→i0/w0/Q, 不在 hook 目标签名内));
    // 23.0.0.2 轮换为 kpe(a(PostData,int)/c(PbContent)/内嵌
    // b(ArrayList,ArrayList,CHM,int,String) 与 eke 同签名同字段名);
    // 旧名(如 22.15.5.0 的 eke)被宿主回收复用为
    // 无关节点时, 类存在但 c(PbContent) 已不存在,
    // findAndHookMethod 按参数精确匹配自动落空到下一候选
    // 23.1.1.0 bpe 保留 a(PostData,int) 与 c(PbContent)。
    "com.baidu.tieba.bpe",
    "com.baidu.tieba.kpe",
    "com.baidu.tieba.eke",
    "com.baidu.tieba.l8e",
    "com.baidu.tieba.f7e",
    "com.baidu.tieba.kwd",
    "com.baidu.tieba.u2e",
    "com.baidu.tieba.y4e"
)
