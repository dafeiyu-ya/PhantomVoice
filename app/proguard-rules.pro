# 1. uid=1000 音频桥子进程入口（通过 /system/bin/app_process64 按类名反射启动，禁止混淆/裁剪）
-keep class com.phantomvoice.app.bridge.AudioBridgeChildMain { *; }
-keep class com.phantomvoice.app.bridge.AudioBridgeChildMain$** { *; }
-keep class com.phantomvoice.app.bridge.AudioBridgeProtocol { *; }
-keep class com.phantomvoice.app.bridge.AudioBridgeProtocol$** { *; }

# 2. HiddenApiBypass 与 Shizuku（用于解除隐藏 API 限制与免 Root shell 音频桥启动）
-keep class org.lsposed.hiddenapibypass.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }

# 3. kotlinx.serialization（DataStore 持久化配置模型）与全部业务枚举（Service / MCP 依赖 valueOf / name）
-keepattributes *Annotation*, InnerClasses, Signature
-keep,includedescriptorclasses class com.phantomvoice.app.data.**$$serializer { *; }
-keepclassmembers class com.phantomvoice.app.data.** {
    *** Companion;
}
-keepclasseswithmembers class com.phantomvoice.app.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class com.phantomvoice.app.** { *; }
-keep enum com.phantomvoice.app.** { *; }

# 4. OkHttp / Kotlinx 常见可选平台探测类告警抑制
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
