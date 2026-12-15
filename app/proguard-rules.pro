-allowaccessmodification

# libxposed API 102 入口: 类名由 META-INF/xposed/java_init.list 以字符串形式声明,
# 框架按全限定名反射实例化。被 R8 改名后框架找不到入口 —— 表现为"模块装上但
# 完全不生效", 且没有任何报错, 是最难排查的一类故障。
# (XposedInit 无按名引用: java_init.list 仅声明 ModuleEntry, 直接构造——R8 按
#  可达性即可保留, 不再全量 keep, 交由 R8 裁剪优化)
-keep class gm.tieba.tabswitch.ModuleEntry { *; }

# 兼容层: 框架通过 XposedModule 的公开方法回调, 这些方法名不能变。
# keepnames 而非 keep: 名字全部保留(框架回调链路安全性不变), 仅允许 R8 按
# 可达性裁剪从未引用的死成员(如已删除调用方的旧 API), 体积只减不增
-keepnames class gm.tieba.tabswitch.bridge.** { *; }

# JNI 注册的通用规则: JNI 按方法名+签名匹配, 而 R8 默认会把 native 方法改名
# (如 nativeInstall -> b), 改名后按名解析失败且没有任何异常——表现为对应
# native 功能静默不可用。
# keepclasseswithmembernames + native <methods> 是 JNI 的标准保留规则。
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# (Room keep 规则已删: 规则库改为 framework SQLiteOpenHelper 手写实现,
#  无反射加载的生成类, 无需保留)
# (@Keep 规则已删: 全源码无 @Keep 使用, 该规则从不匹配任何类)
# (keepattributes 已删: 项目自身类无运行时注解/泛型签名反射需求——反射对象
#  全在宿主进程; *Annotation* 会把 @NonNull/@ColorInt 等 CLASS-retention 注解
#  连同内容一起塞进 dex, 纯体积浪费)

# DexKit: libdexkit.so 仅以 Java_org_luckypray_dexkit_DexKitBridge_native* 与
# Java_..._NativeReflect_* 符号为 JNI 入口(so 内字节串实测无指向其他包装类的
# 类名/描述符引用), native 方法名保留已被上方通用 JNI 规则与 AAR 自带 consumer
# 规则覆盖。整包 keep 会让 R8 把 445 个包装类全部保留(dex 实测 290KB, 占 42%),
# 未用到的 Java API 交由 R8 按可达性裁剪
-dontwarn org.luckypray.dexkit.**

-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void check*(...);
    public static void throw*(...);
}
