import java.util.Properties
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// The Gradle project is android/ in the repo (D33); design/, docs/ and scripts/ sit one level up.
val repoRoot: File = rootProject.projectDir.parentFile
// A worktree has no gitignored design/handover/ or keystore.properties, so fall back to the main checkout's
// copy (via commondir).
val handoverRoot: File = run {
    val dotGit = File(repoRoot, ".git")
    if (!dotGit.isFile) return@run repoRoot
    val gitDir = File(providers.fileContents(objects.fileProperty().fileValue(dotGit)).asText.get().trim().removePrefix("gitdir:").trim())
        .let { if (it.isAbsolute) it else File(repoRoot, it.path) }
    val commondir = File(gitDir, "commondir")
    if (!commondir.isFile) return@run repoRoot
    val common = File(commondir.readText().trim()).let { if (it.isAbsolute) it else File(gitDir, it.path) }
    common.canonicalFile.parentFile
}
// Release signing (D27): a gitignored android/keystore.properties in this checkout, else in the main checkout;
// without one the release is unsigned. -Prelease.debugSign=true signs with the debug key (local testing).
val keystoreFile: File? = listOf(rootProject.file("keystore.properties"), File(handoverRoot, "android/keystore.properties"))
    .firstOrNull { it.isFile }
val keystoreProps: Properties? = keystoreFile?.let { f ->
    Properties().apply { load(providers.fileContents(objects.fileProperty().fileValue(f)).asText.get().reader()) }
}
val signingKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
// Problems name the key, never its value; they fail release tasks only, so debug builds keep working.
val signingProblem: String? = keystoreProps?.let { props ->
    val missing = signingKeys.filter { props.getProperty(it).isNullOrBlank() }
    val store = props.getProperty("storeFile")?.takeIf { it.isNotBlank() }?.let(::File)
    val repoRoots = listOf(repoRoot, handoverRoot).map { it.canonicalPath + File.separator }
    when {
        missing.isNotEmpty() -> "keystore.properties: missing key ${missing.joinToString()}"
        !store!!.isAbsolute -> "keystore.properties: storeFile must be an absolute path outside the repo"
        repoRoots.any { store.canonicalPath.startsWith(it) } -> "keystore.properties: storeFile must be outside the repo"
        !store.isFile -> "keystore.properties: storeFile does not exist"
        else -> null
    }
}
val releaseDebugSign = providers.gradleProperty("release.debugSign").map { it.toBoolean() }.getOrElse(false)

// Versions (D27): debug is fixed at 1, so any worktree's debug build installs over any other. Release takes
// -PversionCode=N, else the commit count of HEAD; a shallow clone or missing git fails the release build.
val versionCodeRaw: String? = providers.gradleProperty("versionCode").orNull
val versionCodeProperty: Int? = versionCodeRaw?.trim()?.toIntOrNull()?.takeIf { it > 0 }
fun git(vararg args: String): String? = runCatching {
    providers.exec { commandLine("git", *args); isIgnoreExitValue = true }.standardOutput.asText.get().trim()
}.getOrNull()?.takeIf { it.isNotEmpty() }
val commitCount: Int? = if (git("rev-parse", "--is-shallow-repository") == "false")
    git("rev-list", "--count", "HEAD")?.toIntOrNull() else null
val releaseVersionCode: Int? = versionCodeProperty ?: commitCount
val versionProblem: String? = when {
    versionCodeRaw != null && versionCodeProperty == null -> "versionCode must be a positive integer"
    releaseVersionCode == null -> "release versionCode: git is missing or the clone is shallow; pass -PversionCode=N"
    else -> null
}
// Backend (ET-59, D30): -Pbackend.url / -Pgoogle.webClientId, else a gitignored android/backend.properties (this
// checkout, then the main checkout). Blank means the account features are hidden. Never commit real values.
val backendFile: File? = listOf(rootProject.file("backend.properties"), File(handoverRoot, "android/backend.properties"))
    .firstOrNull { it.isFile }
val backendProps: Properties = Properties().apply {
    backendFile?.let { f -> load(providers.fileContents(objects.fileProperty().fileValue(f)).asText.get().reader()) }
}
fun backendValue(key: String): String =
    (providers.gradleProperty(key).orNull ?: backendProps.getProperty(key) ?: "").trim()
val backendUrl: String = backendValue("backend.url").trimEnd('/')
val googleWebClientId: String = backendValue("google.webClientId")
// Both go into generated Java strings, so only plain URL and client-id characters are allowed (any build fails).
if (!Regex("[A-Za-z0-9.:/\\[\\]_-]*").matches(backendUrl)) throw GradleException("backend.url has characters that are not allowed")
if (!Regex("[A-Za-z0-9._-]*").matches(googleWebClientId)) throw GradleException("google.webClientId has characters that are not allowed")
// Release builds refuse a non-https backend (checked before any release task runs, like signing).
val backendProblem: String? = if (backendUrl.isNotEmpty() && !backendUrl.startsWith("https://"))
    "backend.url must start with https:// in a release build" else null
val releaseVersionName: String = providers.gradleProperty("versionName").orNull ?: "0.2.${releaseVersionCode ?: 0}"

android {
    namespace = "com.elasticninja.trainer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.elasticninja.trainer"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.2-debug"
        buildConfigField("String", "BACKEND_URL", "\"$backendUrl\"")
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"$googleWebClientId\"")
    }
    signingConfigs {
        if (keystoreProps != null && signingProblem == null) create("release") {
            storeFile = File(keystoreProps.getProperty("storeFile"))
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
                keystoreProps != null && signingProblem == null -> signingConfigs.getByName("release")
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
    buildFeatures { compose = true; buildConfig = true }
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

// -Phandover.page=<path> is strict; -Phandover.page= (blank) means "no page" and stays lenient.
val pageProperty = providers.gradleProperty("handover.page")
val explicitPage = pageProperty.filter { it.isNotBlank() }
val handoverPage: File = if (pageProperty.orNull?.isBlank() == true) layout.buildDirectory.file("no-handover-page").get().asFile
else explicitPage.map { rootProject.file(it) }.getOrElse(
    File(repoRoot, "design/handover/index.html").takeIf { it.isFile } ?: File(handoverRoot, "design/handover/index.html"))

fun registerHandoverTask(taskName: String, release: Boolean) = tasks.register<GenerateHandoverAssets>(taskName) {
    val scriptsDir = rootProject.layout.projectDirectory.dir("../scripts")
    page.from(handoverPage)
    pagePath.set(handoverPage)
    pin.from(File(repoRoot, "design/handover.sha256"))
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
    onVariants(selector().withBuildType("release")) { v ->
        v.outputs.forEach { it.versionCode.set(releaseVersionCode ?: 1); it.versionName.set(releaseVersionName) }
    }
    onVariants { v ->
        val task = if (v.buildType == "release") generateReleaseHandoverAssets else generateHandoverAssets
        v.sources.assets?.addGeneratedSourceDirectory(task, GenerateHandoverAssets::outputDir)
    }
}
// Signing or version problems fail release builds only (checked before any release task runs).
val releaseProblems: List<String> = listOfNotNull(signingProblem, versionProblem, backendProblem)
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    doFirst { if (releaseProblems.isNotEmpty()) throw GradleException(releaseProblems.joinToString("; ")) }
}
tasks.withType<Test>().configureEach {
    dependsOn(generateHandoverAssets)
    // Re-run the tests when the generated programme appears, changes or goes away.
    val dir = generateHandoverAssets.flatMap { it.outputDir }
    inputs.files(dir).withPropertyName("handoverAssets").withPathSensitivity(PathSensitivity.RELATIVE)
    // The page and its pin are inputs too, so a changed page or pin re-runs page-dependent tests.
    inputs.files(handoverPage, File(repoRoot, "design/handover.sha256")).withPropertyName("handoverPage")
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
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play)
    implementation(libs.googleid)
    implementation(libs.work.runtime.ktx)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
