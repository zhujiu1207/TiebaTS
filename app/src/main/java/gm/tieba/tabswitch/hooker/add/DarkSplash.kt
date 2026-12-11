package gm.tieba.tabswitch.hooker.add

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.bridge.XC_MethodHook
import gm.tieba.tabswitch.bridge.XposedBridge
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hooker.MAIN_TAB_ACTIVITY
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.util.Logger
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * 启动画面深色化：系统深色模式下冷启动贴吧时，启动瞬间的白色遮罩/白屏改为
 * #121212 深色底 + 深色版贴吧品牌图（assets/splash/tieba_brand_dark.png）。
 *
 * 方案移植自 ForbidAd4TieBa 的 SystemSplashFeature / LaunchSplashFeature /
 * SplashBackground（均为 GPL-3.0，品牌图资源亦取自该仓库）。两条链路，均只在
 * 系统 uiMode = NIGHT_YES 时生效（与原方案一致，跟随的是<b>系统</b>深色模式，
 * 不是贴吧自身的皮肤状态——SystemUI 进程读不到宿主皮肤）：
 *
 * 1. SystemUI 进程（Android 12+）：hook `android.window.SplashScreenView$Builder.build`。
 *    Android 12 的系统启动画面（StartingSurface）由 SystemUI 创建，白底就来自
 *    builder 里的 mBackgroundColor / mOverlayDrawable（旧式 layer-list：
 *    白 ColorDrawable + 品牌 BitmapDrawable）。必须在 build() <b>之前</b>改写
 *    字段——build 时读取一次生成 SplashScreenView，改晚不生效。ColorOS 还要
 *    额外 hook `OplusShellStartingWindowManager.setContentViewBackground`
 *    （它在框架 Builder 之后又排了一次背景赋值，会覆盖深色）。
 *    本链路需要用户在 LSPosed 里给模块勾选「系统界面」作用域并重启系统界面，
 *    详见 README。
 *
 * 2. 宿主进程：hook `MainTabActivity.onCreate`（after），把宿主 launch theme 的
 *    window 背景（同一个 layer-list 白底品牌图）和内容区那个全屏空 FrameLayout
 *    占位遮罩一并换色——系统启动画面退出后、首页首帧前露出的白屏由这里兜住。
 *
 * 安全策略：识别不了的 Drawable 结构一律不动（宁可留白也不误染无关内容，
 * 与原方案 SplashBackground.recolor 的契约一致）；所有反射/绘制异常就地吞掉
 * 并留痕，不能击穿宿主主线程或 SystemUI。
 */
class DarkSplash : XposedContext(), IHooker {

    override fun key(): String {
        return KEY
    }

    override fun hook() {
        // 宿主进程: 首帧前白屏遮罩 → 深色(原方案 LaunchSplashFeature)
        hookSafely(key(), "launch-window") {
            hookAfterMethod(
                MAIN_TAB_ACTIVITY, "onCreate", Bundle::class.java
            ) { param ->
                val activity = param.thisObject as? Activity ?: return@hookAfterMethod
                try {
                    recolorLaunchWindow(activity)
                } catch (t: Throwable) {
                    Logger.log("DarkSplash: 宿主启动窗口改色失败 -- $t")
                }
            }
        }
    }

    companion object {
        const val KEY = "dark_splash"

        // 深色启动底色（沿用原方案 #FF121212）
        private const val DARK_SPLASH_BACKGROUND = -0xEDEDEE

        private const val ASSET_PATH = "assets/splash/tieba_brand_dark.png"
        private const val TARGET_PACKAGE = "com.baidu.tieba"

        @Volatile
        private var sBranding: Bitmap? = null
        private val sBrandingAttempted = AtomicBoolean(false)

        /**
         * SystemUI 进程入口(由 XposedInit 在系统界面作用域分发, 不经 hooker 注册表):
         * 安装 Android 12+ 系统启动画面的深色化钩子。本方法不依赖宿主 Preferences/
         * 规则库, 日志走框架通道。
         */
        fun installSystemSplash(cl: ClassLoader) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                XposedBridge.log("DarkSplash: 系统启动画面需 Android 12+, 跳过")
                return
            }
            val targets = resolveSystemTargets(cl) ?: return
            try {
                XposedBridge.hookMethod(
                    targets.buildMethod,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            try {
                                applyToSystemBuilder(targets, param.thisObject ?: return)
                            } catch (t: Throwable) {
                                XposedBridge.log("DarkSplash: 系统启动画面实例跳过: $t")
                            }
                        }
                    }
                )
                XposedBridge.log("DarkSplash: system splash hook INSTALLED")
            } catch (t: Throwable) {
                XposedBridge.log("DarkSplash: system splash hook install failed: $t")
            }
            installColorOsSplashHook(cl)
        }

        private class SystemTargets(
            val buildMethod: Method,
            val contextField: Field,
            val overlayField: Field,
            val setBackgroundMethod: Method,
        )

        // 框架契约: android.window.SplashScreenView$Builder 的字段/方法按名字直接
        // 取(与 SDK 公共 API 无关的隐藏字段), 任一不匹配则整体放弃(留白不误染)
        private fun resolveSystemTargets(cl: ClassLoader): SystemTargets? = try {
            val builder = Class.forName("android.window.SplashScreenView\$Builder", false, cl)
            val view = Class.forName("android.window.SplashScreenView", false, cl)

            fun field(name: String, type: Class<*>): Field = builder.getDeclaredField(name).apply {
                check(!Modifier.isStatic(modifiers) && this.type == type) { "invalid splash field: $name" }
                isAccessible = true
            }

            fun method(name: String, result: Class<*>, vararg params: Class<*>): Method =
                builder.getDeclaredMethod(name, *params).apply {
                    check(!Modifier.isStatic(modifiers) && returnType == result) {
                        "invalid splash method: $name"
                    }
                    isAccessible = true
                }

            SystemTargets(
                buildMethod = method("build", view),
                contextField = field("mContext", Context::class.java),
                overlayField = field("mOverlayDrawable", Drawable::class.java).apply {
                    check(!Modifier.isFinal(modifiers)) { "splash overlay is final" }
                },
                setBackgroundMethod = method("setBackgroundColor", builder, Int::class.javaPrimitiveType!!),
            ).also { XposedBridge.log("DarkSplash: system splash targets resolved") }
        } catch (t: Throwable) {
            XposedBridge.log("DarkSplash: resolve system splash targets failed: $t")
            null
        }

        // build() 之前改写 builder: mBackgroundColor 置深色, overlay 换成深色品牌图。
        // overlay 有无状态必须保持不变(旧式启动窗口靠 overlay 绘制, 现代窗口用
        // 背景色; 两种语义不能互相添加/删除)
        private fun applyToSystemBuilder(targets: SystemTargets, builder: Any) {
            val context = targets.contextField.get(builder) as? Context ?: return
            val color = splashDarkColor(context.applicationInfo.packageName) ?: return
            val original = targets.overlayField.get(builder) as? Drawable
            val branding = loadBranding()
            val replacement = if (original != null && branding != null) {
                recolorSplashArtwork(original, color, context.resources, branding)
            } else null
            if (original != null && replacement == null) {
                // 有 overlay 但结构不认识: 只改背景色会被白底 overlay 盖住, 放弃本次
                return
            }
            targets.setBackgroundMethod.invoke(builder, color)
            if (replacement != null) targets.overlayField.set(builder, replacement)
        }

        // ColorOS 在框架 Builder 之后还会调 setContentViewBackground 重新赋值背景,
        // 不改这里深色会被它覆盖回白色(原方案同款 OEM 兼容)
        private fun installColorOsSplashHook(cl: ClassLoader) {
            try {
                val manager = Class.forName(
                    "com.android.wm.shell.startingsurface.OplusShellStartingWindowManager", false, cl
                )
                val view = Class.forName("android.window.SplashScreenView", false, cl)
                val method = manager.getDeclaredMethod(
                    "setContentViewBackground", view, Drawable::class.java
                ).apply {
                    check(!Modifier.isStatic(modifiers) && returnType == Void.TYPE) {
                        "invalid ColorOS splash method"
                    }
                    isAccessible = true
                }
                XposedBridge.hookMethod(
                    method,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            try {
                                val splashView = param.args.getOrNull(0) as? View ?: return
                                val original = param.args.getOrNull(1) as? Drawable ?: return
                                val context = splashView.context
                                val color = splashDarkColor(context.applicationInfo.packageName) ?: return
                                val branding = loadBranding() ?: return
                                val replacement = recolorSplashArtwork(
                                    original, color, context.resources, branding
                                ) ?: return
                                // 在 ColorOS 把它捕获进排队的 setBackground 任务前替换
                                param.args[1] = replacement
                            } catch (t: Throwable) {
                                XposedBridge.log("DarkSplash: ColorOS 启动画面实例跳过: $t")
                            }
                        }
                    }
                )
                XposedBridge.log("DarkSplash: ColorOS splash hook INSTALLED")
            } catch (ignored: Throwable) {
                // OEM 启动窗口类缺失 = 非 ColorOS, 正常路径, 无需留痕
            }
        }

        private fun splashDarkColor(packageName: String): Int? =
            if (packageName == TARGET_PACKAGE &&
                Resources.getSystem().configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            ) DARK_SPLASH_BACKGROUND else null

        // 宿主启动窗口改色(原方案 LaunchSplashContract + SplashBackground 同构):
        // window 背景与内容区占位遮罩是同一份 layer-list 的两个 Drawable 实例,
        // 必须都换, 否则系统画面退出后会闪一帧白
        private fun recolorLaunchWindow(activity: Activity) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            val color = splashDarkColor(activity.applicationInfo.packageName) ?: return
            val branding = loadBranding() ?: return
            val window = activity.window ?: return
            val windowBackground = window.decorView.background ?: return
            val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
            val cover = findLaunchCover(content, windowBackground) ?: run {
                Logger.log("DarkSplash: 未找到启动占位遮罩, 跳过宿主窗口改色")
                return
            }
            val coverBackground = recolorSplashArtwork(
                cover.background, color, activity.resources, branding
            ) ?: return
            val newWindowBackground = recolorSplashArtwork(
                windowBackground, color, activity.resources, branding
            ) ?: return
            cover.background = coverBackground
            window.setBackgroundDrawable(newWindowBackground)
            Logger.log("DarkSplash: 宿主启动窗口已改深色")
        }

        // 占位遮罩识别(原方案 LaunchSplashContract.placeholder 同构): 内容区里
        // 唯一一个全屏、无子 View、可见, 且背景品牌图与 window 背景同一 bitmap/
        // gravity 的空 FrameLayout。多个候选 = 歧义, 不改
        private fun findLaunchCover(content: ViewGroup, windowBackground: Drawable): View? {
            val artwork = splashArtwork(windowBackground) ?: return null
            var match: View? = null
            for (index in 0 until content.childCount) {
                val child = content.getChildAt(index)
                if (child.javaClass != FrameLayout::class.java) continue
                if ((child as FrameLayout).childCount != 0 || child.visibility != View.VISIBLE) continue
                val layout = child.layoutParams ?: continue
                if (layout.width != ViewGroup.LayoutParams.MATCH_PARENT ||
                    layout.height != ViewGroup.LayoutParams.MATCH_PARENT
                ) continue
                val candidate = splashArtwork(child.background) ?: continue
                if (candidate.bitmap !== artwork.bitmap || candidate.gravity != artwork.gravity) continue
                if (match != null) return null // 歧义遮罩不能改
                match = child
            }
            return match
        }

        // 启动图结构: layer-list 恰好两层, 第 0 层是纯色底, 第 1 层是品牌位图
        private fun splashArtwork(drawable: Drawable?): BitmapDrawable? {
            val layers = drawable as? LayerDrawable ?: return null
            if (layers.numberOfLayers != 2 || layers.getDrawable(0) !is ColorDrawable) return null
            return layers.getDrawable(1) as? BitmapDrawable
        }

        // 原样保留几何/状态, 只换颜色与品牌图(原方案 SplashBackground.recolor 同构)。
        // 不传 Resources 构造副本: 宿主已按自身密度解析过层几何, 换资源会二次缩放
        private fun recolorSplashArtwork(
            drawable: Drawable?,
            color: Int,
            resources: Resources,
            branding: Bitmap,
        ): Drawable? = when (drawable) {
            is ColorDrawable -> ColorDrawable(color)
            is LayerDrawable -> {
                val original = splashArtwork(drawable)
                if (original == null) null else {
                    val copy = drawable.constantState?.newDrawable()?.mutate() as? LayerDrawable
                    copy?.apply {
                        setDrawable(0, ColorDrawable(color))
                        setDrawable(
                            1,
                            BitmapDrawable(resources, branding).apply {
                                gravity = original.gravity
                                alpha = original.alpha
                                isAutoMirrored = original.isAutoMirrored
                                isFilterBitmap = original.isFilterBitmap
                                setTileModeXY(original.tileModeX, original.tileModeY)
                            }
                        )
                        bounds = drawable.bounds
                        level = drawable.level
                        state = drawable.state
                        layoutDirection = drawable.layoutDirection
                    }
                }
            }
            else -> null
        }

        // 模块 APK 内读取深色品牌图(1080x360, xxhdpi 画布)。读失败只留痕返回 null,
        // 后续两条链路都退化为"不改"——启动画面留白好过误染
        private fun loadBranding(): Bitmap? {
            sBranding?.let { return it }
            if (!sBrandingAttempted.compareAndSet(false, true)) return null
            return try {
                val bitmap = ZipFile(XposedContext.sPath).use { apk ->
                    val entry = apk.getEntry(ASSET_PATH) ?: error("asset missing: $ASSET_PATH")
                    apk.getInputStream(entry).use { stream ->
                        BitmapFactory.decodeStream(
                            stream, null,
                            BitmapFactory.Options().apply {
                                inScaled = false
                                inPreferredConfig = Bitmap.Config.ARGB_8888
                            }
                        )
                    }
                } ?: error("decode failed: $ASSET_PATH")
                bitmap.apply { density = DisplayMetrics.DENSITY_XXHIGH }.also { sBranding = it }
            } catch (t: Throwable) {
                XposedBridge.log("DarkSplash: 读取深色品牌图失败: $t")
                null
            }
        }
    }
}