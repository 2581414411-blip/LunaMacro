# Nexus Agent ProGuard 规则

# ---------------------------------------------------------------------------
# 通用：注解与泛型签名要留
#   Moshi 的 KotlinJsonAdapterFactory 走 kotlin-reflect，反序列化时靠
#   kotlin.Metadata 里的参数名回填构造器；Metadata 被裁掉就只剩
#   "Required value 'xxx' missing" 之类的空指针级报错。
# ---------------------------------------------------------------------------
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses
-keepattributes EnclosingMethod
-keepattributes RuntimeVisibleAnnotations
-keepattributes RuntimeVisibleParameterAnnotations
-keepattributes AnnotationDefault
-keepattributes MethodParameters

# Shizuku
-keep class rikka.shizuku.** { *; }

# ONNX Runtime
-keep class ai.onnxruntime.** { *; }

# Moshi
-keep class com.squareup.moshi.** { *; }
-keepclasseswithmembers class * {
    @com.squareup.moshi.* <methods>;
}
-keep class kotlin.Metadata { *; }
-keepclassmembers class kotlin.Metadata { *; }
-keep class kotlin.reflect.** { *; }
-dontwarn kotlin.reflect.**

# ---------------------------------------------------------------------------
# sherpa-onnx：整包禁混淆
#   这些类的 native 方法按 "包名_类名_方法名" 的 JNI 符号绑定，类名或方法名
#   被改一个字符，System.loadLibrary 成功但调用时直接 UnsatisfiedLinkError。
#   官方 Kotlin 封装是三方代码（com/k2fsa/sherpa/onnx 禁止修改），只能靠 keep。
# ---------------------------------------------------------------------------
-keep class com.k2fsa.sherpa.onnx.** { *; }

# 自研 MNN / LLM 的 JNI 入口（mnn_recognizer.cpp、llm.cpp 里 RegisterNatives 反查）
-keep class com.nexus.agent.game.LocalRecognizerNative { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# ---------------------------------------------------------------------------
# 插件清单：导入插件时用 Moshi 反射解析 JSON，字段名必须与 JSON key 对齐
# ---------------------------------------------------------------------------
-keep class com.nexus.agent.plugin.PluginManifest { *; }
-keep class com.nexus.agent.plugin.PluginManifest$* { *; }

# Room：生成的 Impl 由 RoomDatabase 反射按命名约定查找
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class * extends androidx.room.RoomDatabase$Callback { *; }
-dontwarn androidx.room.paging.**

# 无障碍服务 / 前台服务 / 服务组件由系统按清单里的类名实例化，不能改名
-keep class com.nexus.agent.accessibility.** extends android.accessibilityservice.AccessibilityService { *; }
-keep class com.nexus.agent.system.** extends android.app.Service { *; }
-keep class com.nexus.agent.overlay.** extends android.app.Service { *; }
-keep class com.nexus.agent.speech.** extends android.app.Service { *; }
-keep class com.nexus.agent.schedule.** extends android.content.BroadcastReceiver { *; }
