import org.gradle.api.DefaultTask
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.result.ResolutionResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.notice.android"
    compileSdk = 35
    // 构建容器(notice-android-rust-builder)预装 build-tools 35.0.0;显式声明避免 AGP 默认
    // 回退 34.0.0 导致每次容器重建重新下载(网络偶发 zip 损坏,见最终修复报告)。
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.notice.android"
        minSdk = 29
        targetSdk = 35
        versionCode = 8
        versionName = "1.1.5"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += setOf("arm64-v8a")
        }
    }

    // Task 4:复用内源开源版 release.keystore(文件与口令均已 .gitignore,严禁入库)。
    // 口令优先级:环境变量 KEYSTORE_PASSWORD > client/android/key 文件(与上游同款约定)。
    // 与 debug 相同加存在性守卫:新克隆没有 keystore 时仍能 debug 构建(release 变体回落未签名)。
    val releaseKeystore = rootProject.file("release.keystore")
    val releaseKeyFile = rootProject.file("key")
    val releaseStorePassword = System.getenv("KEYSTORE_PASSWORD")
        ?: releaseKeyFile.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    if (releaseKeystore.exists() && releaseStorePassword.isNullOrBlank()) {
        // 配置期明确报错:绝不把空口令交给 keystore(否则要到打包/apksigner 阶段才报难定位的错)。
        // 仅覆盖"有 release.keystore 却没给口令"这一异常状态;没有 keystore 的新克隆不受影响。
        throw GradleException(
            "release.keystore 存在但找不到签名口令:请设置环境变量 KEYSTORE_PASSWORD," +
                "或放置 client/android/key 文件(600,已被 .gitignore 排除)。",
        )
    }
    if (releaseKeystore.exists()) {
        signingConfigs {
            create("release") {
                storeFile = releaseKeystore
                storePassword = releaseStorePassword
                keyAlias = System.getenv("KEY_ALIAS") ?: "notice"
                keyPassword = System.getenv("KEY_PASSWORD") ?: storePassword
            }
        }
    }
    buildTypes {
        release {
            // 2026-09-23:决策 A 的"R8/keep 规则另立任务"在本轮体积优化中完成。
            // keep 规则见 proguard-rules.pro:JNA/uniffi 反射绑定 + native 方法名 + Room 实体。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseKeystore.exists()) signingConfig = signingConfigs.getByName("release")
        }
    }

    // 体积优化(2026-09-23):AGP 默认 dex 不压缩、且 extractNativeLibs=false 时 .so 也不能压缩,
    // 导致 APK 里 17.5MB/17.9MB 是 Stored(0% 压缩)。这里显式走 legacy 打包(=压缩):
    // 用"安装时解压 .so 到 /data + 启动时解压 dex"换体积(dex 11.15→4.31MB、so 5.32→2.06MB)。
    // jniLibs 压缩要求 extractNativeLibs=true,由 AGP 写入合并后的 manifest(构建后用 aapt2 复核)。
    packaging {
        dex { useLegacyPackaging = true }
        jniLibs { useLegacyPackaging = true }
    }

    // 固定 debug 签名:容器每次重建会生成新的 ~/.android/debug.keystore → 连续两次构建签名不同,
    // 真机 adb install -r 报 INSTALL_FAILED_UPDATE_INCOMPATIBLE(AGENTS §10)。keystore 不入库,缺失时回落默认。
    val pinnedDebug = rootProject.file("debug.keystore")
    if (pinnedDebug.exists()) {
        signingConfigs {
            create("debugPinned") {
                storeFile = pinnedDebug
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }
    buildTypes {
        getByName("debug") {
            if (pinnedDebug.exists()) signingConfig = signingConfigs.getByName("debugPinned")
        }
    }

    buildFeatures {
        buildConfig = true   // Task 5:E2E 用 BuildConfig.DEBUG 守卫注入入口
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }

    sourceSets {
        getByName("main").java.srcDir("src/main/java")
    }
}

// U4:构建期生成第三方依赖清单。
// license 信息来源(2026-09-24 实测):
//   - Gradle 解析 API 不暴露 license;Gradle Module Metadata(.module)里也没有该字段
//     (fragment-1.5.4.module 命中 0,同版本 .pom 命中 3)⇒ 只能取 POM。
//   - **ArtifactResolutionQuery + MavenPomArtifact 在本工程不可用**:Gradle 8.9 + AGP 8.7.3 下
//     MavenPomArtifact 这个 artifact type 未被注册,query.resolvedComponents 恒为 0(实测 83/83
//     全回落;单独查 androidx.activity / io.noties.markwon / net.java.dev.jna 也都是 0;
//     试过 apply("maven-publish") 无效,legacy "maven" 插件在 Gradle 7+ 已移除)。
//   ⇒ 改用 artifact-only 记法 `group:module:version@pom` 的 detached configuration 解析 POM 文件:
//     公开 API、跟随 dependencyResolutionManagement 的仓库(含镜像),**不读 ~/.gradle/caches**。
//
// 接线必须让任务把输出目录**声明为属性**,否则 addGeneratedSourceDirectory 拿不到值。
// 用抽象任务类暴露 @OutputDirectory(而不是在 doLast 里捕一个局部变量)。
// (草稿版已删除 —— 它与本抽象任务类同名,同时存在会 Conflicting declarations)
abstract class GenerateThirdPartyNotices : DefaultTask() {
    @get:OutputDirectory abstract val outputDir: DirectoryProperty
    @get:Classpath abstract val runtimeClasspath: ConfigurableFileCollection

    /**
     * 解析结果,由注册处经 `configurations.named(...).map { it.incoming.resolutionResult }` 注入。
     * 为什么单独传:`ConfigurableFileCollection` **没有** `incoming` API(那是 `Configuration` 的),
     * 只有 `incoming` 才能拿到 `ResolutionResult`。
     */
    @get:Internal abstract val resolutionResult: Property<ResolutionResult>

    @TaskAction
    fun generate() {
        val resolution = resolutionResult.get()
        val ids = resolution.allComponents
            .map { it.id }
            .filterIsInstance<ModuleComponentIdentifier>()
            .distinct()
            .sortedBy { it.group + ":" + it.module }

        // 构建期断言(spec U4):清单非空,且条目数 ≥ 直接依赖数。
        check(ids.isNotEmpty()) {
            "第三方清单为空:releaseRuntimeClasspath 未解析到任何模块依赖"
        }
        val directModules = resolution.root.dependencies
            .mapNotNull { it.requested as? ModuleComponentSelector }
            .distinctBy { it.group + ":" + it.module }
        check(ids.size >= directModules.size) {
            "第三方清单条目(" + ids.size + ")少于直接依赖数(" + directModules.size + "):解析结果不完整"
        }

        // 一次性解析全部依赖的 POM(artifact-only 记法;transitive=false 只拿 pom 不拉依赖树)。
        // lenient:个别取不到 POM 的模块只回落它自己,不拖垮整次构建。
        val pomDeps = ids.map {
            project.dependencies.create(it.group + ":" + it.module + ":" + it.version + "@pom")
        }
        val pomConf = project.configurations.detachedConfiguration(*pomDeps.toTypedArray())
        pomConf.isTransitive = false
        val poms = mutableMapOf<String, File>()
        pomConf.incoming.artifactView { isLenient = true }.artifacts.artifacts.forEach { artifact ->
            (artifact.id.componentIdentifier as? ModuleComponentIdentifier)?.let { cid ->
                poms[cid.group + ":" + cid.module] = artifact.file
            }
        }

        // B2(整支评审 I3):POM 文件必须每个模块都拿到。缺文件会让该条静默回落,
        // 仅靠"全部回落才 fail"抓不住部分缺失。
        val expectedKeys = ids.map { it.group + ":" + it.module }.toSet()
        val missingPoms = expectedKeys - poms.keys
        check(missingPoms.isEmpty()) {
            "以下模块未取到 POM(共 " + missingPoms.size + " 条):" + missingPoms.sorted().joinToString(", ") +
                "。POM 解析未生效不得静默产出假清单。"
        }

        val sb = StringBuilder()
        var realLicenses = 0
        val fallbacks = mutableListOf<String>()
        ids.forEach { id ->
            val key = id.group + ":" + id.module
            val license = poms[key]?.let { readLicenseFromPom(it) } ?: "见项目主页"
            if (license == "见项目主页") fallbacks += key else realLicenses++
            sb.append(id.group).append(':').append(id.module).append(':').append(id.version).append('\n')
            sb.append("  license: ").append(license).append('\n')
        }
        // B1(整支评审 I3):部分回落也要可见。只允许「POM 本身就没有 <licenses>」的两条已知项,
        // 其余任何回落(POM 缺 license / 解析异常 / 仓库缺 POM)一律 fail —— 避免只有整片回落才报警。
        // 注意:实测(2026-09-24 本轮)实际坐标是 com.atlassian.commonmark:commonmark(不是 org.commonmark),
        // 这是 markwon 4.6.2 拉入的真实 group;白名单必须与解析结果逐字一致,否则构建会(正确地)fail。
        val fallbackAllowlist = setOf("com.atlassian.commonmark:commonmark", "com.google.guava:listenablefuture")
        val unexpected = fallbacks.filterNot { it in fallbackAllowlist }
        check(unexpected.isEmpty()) {
            "第三方清单出现预期外的 license 回落(共 " + unexpected.size + " 条):" + unexpected.sorted().joinToString(", ") +
                "。白名单仅 " + fallbackAllowlist.sorted().joinToString(", ") +
                "(这两条 POM 本身无 <licenses>);其余回落说明 POM 解析未生效。"
        }

        val out = outputDir.get().file("third_party_notices.txt").asFile
        out.parentFile.mkdirs()
        out.writeText(sb.toString())
        // B3(整支评审 I3):产物存在性 —— 便宜的构建期断言,确保生成物真的非空且条目数 ≥ 直接依赖数。
        check(out.isFile && out.length() > 0L) {
            "第三方清单未写出或为空:" + out.absolutePath
        }
        val entryCount = out.readLines().count { it.isNotBlank() && !it.startsWith(" ") }
        check(entryCount >= directModules.size) {
            "第三方清单条目(" + entryCount + ")少于直接依赖数(" + directModules.size + "):生成物不完整(" + out.absolutePath + ")"
        }
        logger.lifecycle(
            "generateThirdPartyNotices: " + ids.size + " 条依赖,其中 " + realLicenses + " 条从 POM 取到 license," +
                " " + fallbacks.size + " 条为白名单内无 license POM(" + fallbacks.sorted().joinToString(", ") + ")")
    }

    /** 从 POM 的 <licenses><license><name> 取名;取不到返回 null(由调用方回落)。 */
    private fun readLicenseFromPom(pom: File): String? = runCatching {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            .apply {
                isNamespaceAware = false
                // B2(整支评审 I3):构建期解析的是远端 POM(镜像可能被投毒),禁 DOCTYPE 与外部实体,
                // 杜绝 XXE 读取本机构建凭据(client/android/key、release.keystore 等)外带。
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            }
            .newDocumentBuilder().parse(pom)
        val nodes = doc.getElementsByTagName("license")
        (0 until nodes.length).firstNotNullOfOrNull { i ->
            val children = nodes.item(i).childNodes
            (0 until children.length).firstOrNull { children.item(it).nodeName == "name" }
                ?.let { children.item(it).textContent }
        }
    }.getOrNull()
}

val generateThirdPartyNotices = tasks.register<GenerateThirdPartyNotices>("generateThirdPartyNotices") {
    // 注意:addGeneratedSourceDirectory 会用 AGP 的资产输出目录覆盖这里
    // (实际产物在 build/generated/assets/generateThirdPartyNotices/third_party_notices.txt,
    //  合并进 APK 的 assets 根 = third_party_notices.txt)。
    outputDir.set(layout.buildDirectory.dir("generated/notices"))
    // 注意:配置查询必须放在**惰性**的 register 动作里 —— AGP 的 *RuntimeClasspath 配置在
    // AGP 的 afterEvaluate 才创建,脚本求值期调用 configurations.named(...) 会立刻抛
    // UnknownConfigurationException(Gradle 8.9 的 named() 此处是即时校验)。
    val releaseRuntimeClasspath = configurations.named("releaseRuntimeClasspath")
    runtimeClasspath.from(releaseRuntimeClasspath)
    // ConfigurableFileCollection 没有 incoming ⇒ 解析结果走 Provider 注入(见属性注释)。
    resolutionResult.set(releaseRuntimeClasspath.map { it.incoming.resolutionResult })
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(generateThirdPartyNotices) { it.outputDir }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    // registerForActivityResult(POST_NOTIFICATIONS 运行时权限)依赖 ComponentActivity
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    // uniffi 生成的绑定在 Android 上经 JNA 加载原生库
    implementation("net.java.dev.jna:jna:5.19.1@aar")

    // Room:消息本地存储 + fingerprint 去重
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // lifecycle
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("androidx.lifecycle:lifecycle-service:2.6.2")
    implementation("androidx.lifecycle:lifecycle-process:2.6.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.2")

    // UI 框架(方案 A):AppCompat 三模式主题(M1 依赖 AppCompatActivity + DayNight)、
    // Material/RecyclerView/Markwon 供 Task 5+ 使用
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.coil-kt:coil:2.6.0") // 不要写 2.7.0:Kotlin 2.0 metadata,与 Kotlin 1.9.24 不兼容

    // JVM 单测(Robolectric 内存 DB)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.10.3")
    testImplementation("androidx.test:core:1.5.0")

    // instrumentation(Espresso 交互测试; 仅本地真机跑 :app:connectedDebugAndroidTest, 不进 CI——CI 无设备)
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
    androidTestImplementation("androidx.test.espresso:espresso-intents:3.5.1")
}
