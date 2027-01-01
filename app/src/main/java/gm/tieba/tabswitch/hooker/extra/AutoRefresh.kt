package gm.tieba.tabswitch.hooker.extra

import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.AcRules.findRule
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hooker.Obfuscated
import gm.tieba.tabswitch.hooker.deobfuscation.Matcher
import gm.tieba.tabswitch.hooker.deobfuscation.StringMatcher

class AutoRefresh : XposedContext(), IHooker, Obfuscated {

    companion object {
        // 23.1.1.0 vqb.a/f/i 保留首读、读盘、自动请求链，onb.a1(null) 转到 U0 发兜底请求。
        private val CACHE_MANAGERS = listOf("com.baidu.tieba.vqb", "com.baidu.tieba.knb", "com.baidu.tieba.gkb")
        private val ADAPTERS = listOf(
            "com.baidu.tieba.onb" to "a1",
            "com.baidu.tieba.fkb" to "J0",
            "com.baidu.tieba.bhb" to "J0"
        )
        private const val DATA_RES_CLASS = "tbclient.Personalized.DataRes"
    }

    override fun key(): String {
        return "auto_refresh"
    }

    override fun matchers(): List<Matcher> {
        return listOf(
            StringMatcher("recommend_frs_refresh_time")
        )
    }

    override fun hook() {
        // 锚点字符串在宿主中有两类消费点, 规则库按 (class, method) 分条产出:
        // 1) fkb.x0(boolean): 回首页/数据陈旧刷新判定 —— 单参 boolean 形状;
        // 2) knb.d(): 重启缓存过期判定(服务器下发 recommend_frs_cache_time=0 时
        //    恒 true, 致冷启动即使缓存命中也无条件发请求刷新) —— 无参 boolean。
        // 钉死语义统一为 false = "缓存未过期, 不刷新"。
        // 3) 写入点 PersonalizePageView$c0.a 与响应分派 fkb.M0 是 void,
        //    两种形状都匹配不上, 自然跳过。
        findRule(matchers()) { _, clazz, method ->
            val targetClass = findClass(clazz)
            val md = XposedHelpers.findMethodExactIfExists(
                targetClass,
                method,
                Boolean::class.javaPrimitiveType
            )?.takeIf {
                it.returnType == Boolean::class.javaPrimitiveType
            }
            if (md != null) {
                hookReplaceMethod(md) { param ->
                    false
                }
                return@findRule
            }
            // 回退分支: 无参 boolean(规则 method 字段消歧, 排除同类的其它无参
            // boolean 如 knb.e()——它只是状态字段读取, 钉死会破坏宿主状态机)
            val mdNoArg = XposedHelpers.findMethodExactIfExists(
                targetClass,
                method
            )?.takeIf {
                it.returnType == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes.isEmpty()
            }
            mdNoArg?.let { hookReplaceMethod(it) { param ->
                false
            } }
        }
        // 阻断自动请求出口, 同时保证缓存可读(探针实证的运行时断点):
        // 冷启早期宿主已在模块 hook 注册前调用过 knb.h()/j(), this.d 门被置位;
        // 页面渲染时 C0 任务再进 a() 时 b=false 跳过 f()、h() 因 this.d=true 早退
        // —— 读盘全程没执行, a() 返回 null, fkb.J0(null) 原生会 D0() 发兜底请求。
        // 三处钩点(条件覆盖, 非目标路径零改动):
        // (1) knb.a() before 兜底直调 f() 读盘(绕过 this.d 门; f() 内的 K 判定
        //     已被下方调度腿钉死为 false, 不会早退) —— 让缓存真可读;
        // (2) knb.i(boolean) 钉死 —— 冷启 h()/j() 自动路径的唯一请求出口
        //     (手动下拉 k1→D0→knb.b 不经过);
        // (3) fkb.J0(null) 分支短路 —— 仅当参数为 null(缓存缺失)时跳过原方法,
        //     不再发 D0() 兜底请求; 非空缓存走完整原生渲染逻辑, 不复刻
        //     Q0/onSuccess/F0 调用链(全量 replace 重实现有偏差风险, 2026-12-20
        //     审查改为条件 before)。i 标志位无需补设: J0 唯一调用方
        //     h.doInBackground 的上游 C0(fkb:3056)已置 i=true。
        // 兼容窗口形状核对: knb 家族 a/f/i(23010 knb a:209/f:269/i:358; 22155 gkb
        // a:209/f:269/i:358; 2215 aab 同构)、fkb 家族 J0(23010 fkb J0:3146; 22155
        // bhb J0:3149; 2215 v6b J0:3149)逐字一致; i(boolean) 单参 boolean 形状
        // 各版唯一。
        runCatching {
            val cacheCls = CACHE_MANAGERS.firstNotNullOf { name ->
                XposedHelpers.findClassIfExists(name, sClassLoader)?.takeIf { candidate ->
                    val read = XposedHelpers.findMethodExactIfExists(candidate, "a")
                    read?.returnType?.name == DATA_RES_CLASS &&
                        XposedHelpers.findMethodExactIfExists(candidate, "f")?.returnType == Void.TYPE &&
                        candidate.declaredFields.any { it.name == "b" && it.type == Boolean::class.javaPrimitiveType }
                }
            }
            // (1) a() 前直调 f(): 只在首调(b=false)且内存为 null 时做一次,
            //     不破坏宿主后续状态机(b 由原方法自置 true)。f() 非 synchronized
            //     且不回调 a(), before 内直调无重入死锁; 并发首调最坏重复一次
            //     读盘解析, 结果幂等
            val flagField = XposedHelpers.findField(cacheCls, "b")
            val readA = XposedHelpers.findMethodExactIfExists(cacheCls, "a")
            val readF = XposedHelpers.findMethodExactIfExists(cacheCls, "f")
            if (readA != null && readF != null) {
                hookBeforeMethod(readA) { param ->
                    val flagB = flagField.getBoolean(param.thisObject)
                    val hasA = XposedHelpers.getObjectField(param.thisObject, "a") != null
                    if (!flagB && !hasA) {
                        readF.invoke(param.thisObject)
                    }
                }
            }
            // (2) i(boolean) 钉死 = 冷启自动请求出口关闭(void 方法 replace 为 null)
            val sendI = XposedHelpers.findMethodExactIfExists(
                cacheCls, "i", Boolean::class.javaPrimitiveType
            )
            sendI?.takeIf { it.returnType == Void.TYPE }?.let { hookReplaceMethod(it) { _ -> null } }
        }.onFailure {
            gm.tieba.tabswitch.util.Logger.log("AutoRefresh: 缓存管理器挂载失败 -- $it")
        }
        runCatching {
            // (3) J0(null) 短路: 仅缓存缺失时跳过原方法(原生 null 分支只会 D0()
            //     发兜底请求), 有缓存时原方法完整执行
            val dataResCls = findClass(DATA_RES_CLASS)
            val dispatch = ADAPTERS.firstNotNullOf { (owner, method) ->
                XposedHelpers.findMethodExactIfExists(owner, sClassLoader, method, dataResCls)
                    ?.takeIf { it.returnType == Void.TYPE }
            }
            hookBeforeMethod(dispatch) { param ->
                if (param.args[0] == null) param.setResult(null)
            }
        }.onFailure {
            gm.tieba.tabswitch.util.Logger.log("AutoRefresh: 阻断腿挂载失败 -- $it")
        }
        // 低分设备调度腿: LowScoreScheduler.K/J("disable_home_cache") 命中时,
        // knb.g() 跳过磁盘缓存直发网络请求(fkb/gkb 家族 104/275/317 行), 且 f()
        // 读盘早退 —— 低分设备上没有这条腿, (1) 的读盘兜底形同虚设, 重启必刷。
        // 钉死方式为 before 短路: 仅当 taskId=="disable_home_cache" 时改写返回值
        // 为 false(=不阻断, 恢复缓存能力), 其它 taskId 一律放行原方法 —— K() 的
        // 全宿主消费面含其它低分域(disable_video_autoplay s1f:567、disable_all_ad
        // tr7:277、disable_home_pb_cdn PPV:2636/4580、disable_webview_proxy wr8:36、
        // low_score_all_web_cost c56:83), 不能整方法 replace(高分真机上原生全
        // false, 整钉会把视频自动播放/CDN/广告预载等一并误开阻断)。
        // 类名 parser.LowScoreScheduler 与消费行号(104/275/317)在 7 个留档版本
        // 逐字一致; 判定方法名轮换 2211/2212=J(String)(单例 s())、2213+=K(String)
        // (单例 t()), 同类内 (String)→boolean 形状全版本唯一(2211/2212 另有无参
        // K() 但参数形状不同, findMethodExactIfExists 精确匹配互不误中)。
        runCatching {
            val schedulerClass = findClass("com.baidu.tieba.parser.LowScoreScheduler")
            val judge = listOf("K", "J").firstNotNullOfOrNull { name ->
                XposedHelpers.findMethodExactIfExists(
                    schedulerClass, name, String::class.java
                )?.takeIf { it.returnType == Boolean::class.javaPrimitiveType }
            }
            if (judge == null) {
                gm.tieba.tabswitch.util.Logger.log("AutoRefresh: 调度判定方法未找到(K/J) -- 调度腿未生效")
                return@runCatching
            }
            hookBeforeMethod(judge) { param ->
                if (param.args[0] == "disable_home_cache") {
                    // 低分设备上该域原生恒 true: 短路为 false 即恢复首页缓存,
                    // 无需原判定参与(冷启早期原生已按 true 跳过缓存直发请求)
                    param.result = false
                }
            }
            gm.tieba.tabswitch.util.Logger.log("AutoRefresh: 调度腿已挂 ${judge.name}")
        }.onFailure {
            gm.tieba.tabswitch.util.Logger.log("AutoRefresh: 调度腿挂载失败 -- $it")
        }
    }
}
