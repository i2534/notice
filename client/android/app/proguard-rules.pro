# ── R8 keep 规则(2026-09-23 体积优化)──────────────────────────────────────────
# release 先前 isMinifyEnabled=false(决策 A),本轮开 R8 以压缩 11.15MB 的 dex。
# 本文件只保留"运行时按名绑定/反射"必需的项;普通 UI/Kotlin 代码交给 R8 正常混淆。
# 注意:R8 只会"变瘦"不会改变行为,但一旦规则漏了就是运行时崩溃 → 改动后必须真机 E2E
#      (安装→启动→连接→收消息→发送→查看列表),不能只看构建成功。

# 1) native 方法名与 libnotice_ffi.so / libnotice_mqtt.so 导出符号一一对应,不可改名
-keepclasseswithmembernames class * { native <methods>; }

# 2) JNA:库接口方法名 → native 符号名是按名映射;Structure 的字段名/注解被反射读取
-keep class com.sun.jna.** { *; }
-keep interface com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { *; }
-keepclassmembers class * implements com.sun.jna.Callback { <methods>; }
-dontwarn java.awt.**

# 3) uniffi 生成的绑定:含 Rust→Kotlin 回调(NoticeEventListener 经 vtable + JNA Callback 反射调用),
#    方法名/字段名/注解都必须保留
-keep class com.notice.android.ffi.** { *; }
-keepclassmembers class com.notice.android.ffi.** { *; }

# 4) Room:只保留反射/生成代码需要的类型 —— 实体与 DAO(注解驱动的生成实现按名引用),
#    RoomDatabase 子类(生成实现按名构造)与 KSP 生成的 *_Impl 类。data 包其余类
#    (Repository/配置存储/统计)走正常混淆,不得再整包保留。
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao class * { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class **_*_Impl { *; }

# 5) JNA @Structure.FieldOrder、Room/AndroidX 运行时注解需要属性表存活
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, MethodParameters, Exceptions
