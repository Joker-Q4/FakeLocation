# ============================================================================
#  FakeLocation / LSPosed 模块 ProGuard 规则
#
#  注意：
#  1. 之前这里写着 -dontshrink / -dontoptimize，等于把 R8 关掉 ——
#     release 包既不删死代码也不优化，这次去掉了；
#  2. 之前还堆着一批别的项目的 keep（com.sky.xposed.frame.*、com.joker.StringFog、
#     rx.**、okhttp3.**、retrofit2.**、bugly 等），本项目根本没有这些依赖，一并清掉。
# ============================================================================

# ---- libxposed 模块入口 ----
# 入口由 APK 里的 META-INF/xposed/java_init.list 声明，LSPosed 按类名加载；
# 因此类名不能变，且在 java_init.list 里出现的名字要随混淆一起改写。
-keep class com.joker.fake.location.Main { *; }
-keep,allowoptimization class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
-adaptresourcefilecontents META-INF/xposed/java_init.list
-dontwarn io.github.libxposed.annotation.**

# ---- Gson 序列化的数据模型（LocationModel 靠字段名读写 JSON）----
-keep class com.joker.fake.location.ui.model.LocationModel { *; }
-keepclassmembers class com.joker.fake.location.ui.model.LocationModel {
    <fields>;
}
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes InnerClasses,EnclosingMethod

# ---- 高德地图 / 搜索 / 定位 SDK（内部大量反射与 JNI 回调）----
# 3D SDK：com.amap.api.maps.* 是公开 API，com.autonavi.base/com.autonavi.amap 是渲染内核，
# 内核里的类名被 native 层按字符串查表用到，一旦被 R8 改名就 UnsatisfiedLinkError / 白图。
-keep class com.amap.api.maps.** { *; }
-keep class com.autonavi.amap.** { *; }
-keep class com.autonavi.base.** { *; }
-keep class com.autonavi.ae.** { *; }
# 2D 时代的 keep 保留着无害（已经不进包，但老设备兜底分支若回滚也不用改规则）
-keep class com.amap.api.maps2d.** { *; }
-keep class com.amap.api.mapcore2d.** { *; }
-keep class com.amap.api.services.** { *; }
-keep class com.amap.api.location.** { *; }
-keep class com.autonavi.** { *; }
-keep class com.loc.** { *; }
-dontwarn com.amap.api.**
-dontwarn com.autonavi.**

# ---- 通知 / 前台服务用到的兼容类 ----
-keep class androidx.core.app.NotificationCompat** { *; }

# ---- XXPermissions / DeviceCompat：通过反射访问隐藏 API ----
-dontwarn com.hjq.permissions.**

# ---- 通用 ----
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn org.jetbrains.annotations.**

# ---- release 剥离日志 ----
# 全项目有 104 处直接 Log.*（另有 Alog 包装），其中 MockLocationService 会把用户坐标
# 打进 logcat。逐处改 Alog 成本高且容易漏，交给 R8 在优化阶段直接删掉调用：
# `-assumenosideeffects` 声明这些方法没有副作用，调用结果没人用时可以整条移除。
#
# 只删 v / d / i，保留 w / e：线上排查还要靠警告与异常栈。
# 注意：这条只在 minifyEnabled=true 时生效（release 已开），debug 包照常输出全量日志。
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

