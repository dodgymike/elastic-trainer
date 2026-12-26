import java.util.Properties
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Release signing (D27): a gitignored keystore.properties at the repo root, else unsigned;
// -Prelease.debugSign=true signs with the debug key for local testing only.
val keystoreProps: Properties? = rootProject.file("keystore.properties").takeIf { it.isFile }
    ?.let { f -> Properties().apply { f.inputStream().use { load(it) } } }
val releaseDebugSign = providers.gradleProperty("release.debugSign").map { it.toBoolean() }.getOrElse(false)
// versionCode: -PversionCode=N, else the commit count of HEAD (grows with every commit), else 1.
val commitCount: Int? = runCatching {
    providers.exec { commandLine("git", "rev-list", "--count", "HEAD"); isIgnoreExitValue = true }
        .standardOutput.asText.get().trim().toIntOrNull()
}.getOrNull()
val appVersionCode: Int = providers.gradleProperty("versionCode").orNull?.toIntOrNull() ?: commitCount ?: 1
val appVersionName: String = providers.gradleProperty("versionName").orNull ?: "0.2.$appVersionCode"

android {
    namespace = "com.elasticninja.trainer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.elasticninja.trainer"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }
    signingConfigs {
        if (keystoreProps != null) create("release") {
            storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = when {
                keystoreProps != null -> signingConfigs.getByName("release")
                releaseDebugSign -> signingConfigs.getByName("debug")
                else -> null
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    testOptions { unitTests.isReturnDefaultValues = true }
}

/**
 * Runs scripts/generate-handover-assets.sh on the local, hash-pinned designer page (static parse, no
 * page code runs). Exit 3 = no page, 4 = pin mismatch, 1 = error. Strict (explicit page or release)
 * fails on any of them; lenient debug warns and the app falls back to the 5-week plan.
 */
abstract class GenerateHandoverAssets : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val page: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val scripts: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val pin: ConfigurableFileCollection
    @get:Internal abstract val pagePath: RegularFileProperty
    @get:Internal abstract val generator: RegularFileProperty
    /** Fail instead of warning: the page was passed explicitly, or this feeds a release variant. */
    @get:Input abstract val failOnError: Property<Boolean>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty
    @get:Inject abstract val exec: ExecOperations

    @TaskAction fun run() {
        val page = pagePath.get().asFile
        val out = exec.exec {
            commandLine("bash", generator.get().asFile.path, page.path, outputDir.get().asFile.path)
            isIgnoreExitValue = true
        }
        if (out.exitValue == 0) return
        val why = when (out.exitValue) { 3 -> "no handover page"; 4 -> "handover page does not match its pin"; else -> "generation failed" }
        val msg = "$name: $why (exit ${out.exitValue}); no 28-day programme"
        if (failOnError.get()) throw GradleException(msg)
        logger.warn(msg)
    }
}

/** Passes the generated assets folder and the page path to unit tests (-Dhandover.assets, -Dhandover.page). */
class HandoverAssetsArg(
    @get:Internal val dir: Provider<Directory>,
    @get:Internal val page: File,
) : CommandLineArgumentProvider {
    override fun asArguments() = listOf(
        "-Dhandover.assets=${dir.get().asFile.absolutePath}",
        "-Dhandover.page=${page.absolutePath}",
    )
}

// A worktree has no gitignored design/handover/, so default to the main checkout's copy (via commondir).
val handoverRoot: File = run {
    val root = rootProject.layout.projectDirectory
    val dotGit = root.file(".git").asFile
    if (!dotGit.isFile) return@run root.asFile
    val gitDir = File(providers.fileContents(root.file(".git")).asText.get().trim().removePrefix("gitdir:").trim())
        .let { if (it.isAbsolute) it else File(root.asFile, it.path) }
    val commondir = File(gitDir, "commondir")
    if (!commondir.isFile) return@run root.asFile
    val common = File(commondir.readText().trim()).let { if (it.isAbsolute) it else File(gitDir, it.path) }
    common.canonicalFile.parentFile
}
// -Phandover.page=<path> is strict; -Phandover.page= (blank) means "no page" and stays lenient.
val pageProperty = providers.gradleProperty("handover.page")
val explicitPage = pageProperty.filter { it.isNotBlank() }
val handoverPage: File = if (pageProperty.orNull?.isBlank() == true) layout.buildDirectory.file("no-handover-page").get().asFile
else explicitPage.map { rootProject.file(it) }.getOrElse(
    rootProject.file("design/handover/index.html").takeIf { it.isFile } ?: File(handoverRoot, "design/handover/index.html"))

fun registerHandoverTask(taskName: String, release: Boolean) = tasks.register<GenerateHandoverAssets>(taskName) {
    val scriptsDir = rootProject.layout.projectDirectory.dir("scripts")
    page.from(handoverPage)
    pagePath.set(handoverPage)
    pin.from(rootProject.layout.projectDirectory.file("design/handover.sha256"))
    scripts.from(scriptsDir.file("generate-handover-assets.sh"), scriptsDir.file("handover-lib.sh"),
        scriptsDir.file("extract-handover.mjs"), scriptsDir.file("extract-pain-copy.mjs"))
    generator.set(scriptsDir.file("generate-handover-assets.sh"))
    failOnError.set(explicitPage.isPresent || release)
    outputDir.convention(layout.buildDirectory.dir("generated/handover/$taskName"))
}
val generateHandoverAssets = registerHandoverTask("generateHandoverAssets", release = false)
val generateReleaseHandoverAssets = registerHandoverTask("generateReleaseHandoverAssets", release = true)

// One task per build type: AGP sets each task's output dir for the variant it feeds.
androidComponents {
    onVariants { v ->
        val task = if (v.buildType == "release") generateReleaseHandoverAssets else generateHandoverAssets
        v.sources.assets?.addGeneratedSourceDirectory(task, GenerateHandoverAssets::outputDir)
    }
}
tasks.withType<Test>().configureEach {
    dependsOn(generateHandoverAssets)
    // Re-run the tests when the generated programme appears, changes or goes away.
    val dir = generateHandoverAssets.flatMap { it.outputDir }
    inputs.files(dir).withPropertyName("handoverAssets").withPathSensitivity(PathSensitivity.RELATIVE)
    // The page and its pin are inputs too, so a changed page or pin re-runs page-dependent tests.
    inputs.files(handoverPage, rootProject.file("design/handover.sha256")).withPropertyName("handoverPage")
        .withPathSensitivity(PathSensitivity.NONE)
    jvmArgumentProviders.add(HandoverAssetsArg(dir, handoverPage))
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
