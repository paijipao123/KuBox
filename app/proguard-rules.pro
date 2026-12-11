# KuBox 不开混淆;以下为 libxposed 官方推荐规则,以后开混淆也安全。
-keep class simple.hook.kubox.** { *; }
-keep public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
-adaptresourcefilecontents META-INF/xposed/java_init.list
