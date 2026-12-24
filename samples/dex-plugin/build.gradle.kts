plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "me.rerere.rikkahub.sampleplugin"
    compileSdk = 37

    defaultConfig {
        applicationId = "me.rerere.rikkahub.sampleplugin"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // 插件只编译期引用 API；运行时由宿主 app 提供 plugin-api 类
    compileOnly(project(":plugin-api"))
}
