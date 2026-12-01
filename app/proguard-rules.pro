# =============================================================================
# GalleryDav — Xposed 模块 R8 规则
# =============================================================================

# Xposed 入口类：保留为种子，允许改名（java_init.list 会被自动改写）
-keep,allowobfuscation class com.muort.gallerydav.xposed.GalleryDavEntry {
    <init>();
}
-keep,allowobfuscation class * extends io.github.libxposed.api.XposedModule

# libxposed 是 compileOnly 桩
-dontwarn io.github.libxposed.api.**

# 同步 java_init.list 中的入口类名
-adaptresourcefilecontents **.list

# Kotlin 元数据兜底（AGP 9 内置 Kotlin 可能带少量元数据）
-keep class kotlin.Metadata { *; }
