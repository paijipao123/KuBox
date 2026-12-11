// 顶层构建脚本(工具链与 WeBox 对齐:AGP 8.2.2 / Kotlin 1.9.22)
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
}
