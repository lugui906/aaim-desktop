plugins {
    kotlin("jvm") version "2.3.21"
    kotlin("plugin.serialization") version "2.3.21"
    application
}

repositories {
    mavenCentral()
    maven("https://maven.aliyun.com/repository/public")
}

dependencies {
    implementation("dev.langchain4j:langchain4j:1.13.1")
    implementation("dev.langchain4j:langchain4j-open-ai:1.13.1")
    // token 计数：上下文压缩要按真实 token 算，不能按字符估。
    // 它本来是 langchain4j 的传递依赖，显式声明以免上游去掉后编译失败。
    implementation("com.knuddels:jtokkit:1.1.0")
    // 必须显式带上 JDK HttpClient provider；缺它会在启动时报
    // HttpClientBuilderFactory: Error accessing configuration file
    implementation("dev.langchain4j:langchain4j-http-client-jdk:1.13.1")
    implementation("io.ktor:ktor-server-core:3.6.0")
    implementation("io.ktor:ktor-server-cio:3.6.0")
    implementation("io.ktor:ktor-server-content-negotiation:3.6.0")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.6.0")
    implementation("io.ktor:ktor-server-cors:3.6.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    // 工具参数容错层（ToolArgs）要用 kotlin.reflect 判断「参数有默认值 / 可空」，
    // 它本来就是传输依赖，显式声明避免上游去掉后编译失败。
    implementation(kotlin("reflect"))
    implementation("org.slf4j:slf4j-simple:2.0.13")
}

kotlin { jvmToolchain(17) }

// 零外部依赖的核心自测：离线可跑，CI 用 ./gradlew selfTest 或 ./gradlew check。
val selfTest = tasks.register<JavaExec>("selfTest") {
    group = "verification"
    description = "Run Aaim core logic self-tests without external test dependencies"
    dependsOn("classes")
    classpath = sourceSets["main"].runtimeClasspath + sourceSets["test"].output
    mainClass.set("aaim.CoreTestsKt")
}
tasks.named("check") { dependsOn(selfTest) }

application { mainClass.set("aaim.MainKt") }

/*
 * 用项目内 vendor 的官方 jar 覆盖 langchain4j 三件套。
 *
 * 为什么需要：本机 Gradle 缓存里的这三个 jar 被 ChinaI3-Android 时期 patch 过
 * （把 String.isEmpty 换成了 com.chinai3.android.agent.ApiShim.isEmpty）。
 * 桌面版没有 ApiShim 这个类，一旦走到流式 SSE 解析就会抛
 * NoClassDefFoundError → 自动回退同步。
 *
 * 直接替换缓存文件没用：Gradle 下次构建发现校验和不对会把它还原回去（实测过）。
 * 所以在 installDist 之后把 vendor 里的官方 jar 复制进去，构建产物就一定是干净的。
 * distZip / 打 deb 都基于 installDist 的产物，所以这一处覆盖就够了。
 */
val vendorLangchain4j = layout.projectDirectory.dir("vendor/langchain4j")

tasks.named<Sync>("installDist") {
    doLast {
        val dst = layout.buildDirectory.dir("install/aaim/lib").get().asFile
        vendorLangchain4j.asFile.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".jar")) {
                f.copyTo(File(dst, f.name), overwrite = true)
            }
        }
        logger.lifecycle("已用 vendor/langchain4j 的官方 jar 覆盖 langchain4j 三件套")
    }
}
