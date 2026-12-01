# =============================================================================
# GalleryDav — Xposed 模块 R8 规则
# =============================================================================

# Xposed 入口类：类名必须保留。
# 之前用 allowobfuscation + -adaptresourcefilecontents 让它改名（结果变成默认包下的单字母类 i），
# 虽然能跑，但排查问题和仓库审核时都很难看，这里直接保留原名。
-keep class com.muort.gallerydav.xposed.GalleryDavEntry {
    <init>();
}
-keep class * extends io.github.libxposed.api.XposedModule

# libxposed 是 compileOnly 桩
-dontwarn io.github.libxposed.api.**

# 同步 java_init.list 中的入口类名
-adaptresourcefilecontents **.list

# Kotlin 元数据兜底（AGP 9 内置 Kotlin 可能带少量元数据）
-keep class kotlin.Metadata { *; }
