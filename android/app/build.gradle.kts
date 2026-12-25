import java.net.URI
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Al cambiar de versión, copia el SHA-256 de «yt-dlp» del archivo SHA2-256SUMS de esa versión
val ytDlpVersion = "2026.12.12"
val ytDlpSha256 = "64dc23fcd1838b1c085d20b4e60c63add7d8847f93348f58f28dc91ddf9a07cf"
val youtubedlAndroid = "0.18.1"

// La clave de firma no está en el repositorio: SIGNING_PROPERTIES apunta a un archivo con
// storeFile, storePassword, keyAlias y keyPassword. Android solo actualiza la app si la clave es la misma.
val signing = System.getenv("SIGNING_PROPERTIES")?.let { path ->
    Properties().apply { file(path).inputStream().use(::load) }
}

android {
    namespace = "io.github.mrsantazos.mp4agif"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.mrsantazos.mp4agif"
        minSdk = 29
        targetSdk = 36
        versionCode = 19
        versionName = "1.15"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    splits.abi {
        isEnable = true
        reset()
        include("arm64-v8a", "armeabi-v7a", "x86_64") // x86_64: solo para emuladores
        isUniversalApk = false
    }
    signingConfigs {
        if (signing != null) create("release") {
            storeFile = file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
        }
    }
    // Python y ffmpeg se ejecutan como programas, así que tienen que quedar extraídos en disco
    packaging.jniLibs.useLegacyPackaging = true
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation("androidx.core:core:1.16.0")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroid")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroid")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517") // en las pruebas sin dispositivo, el de Android está vacío
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}

/** Copia la app web dentro del APK. */
abstract class CopyWebApp : DefaultTask() {
    @get:InputFile
    abstract val page: RegularFileProperty

    @get:InputDirectory
    abstract val icons: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = output.get().asFile
        out.deleteRecursively()
        page.get().asFile.copyTo(out.resolve("index.html"))
        icons.get().asFile.copyRecursively(out.resolve("icons"))
    }
}

/** Descarga yt-dlp para sustituir al que trae la biblioteca, que es más antiguo. */
abstract class DownloadYtDlp : DefaultTask() {
    @get:Input
    abstract val version: Property<String>

    @get:Input
    abstract val sha256: Property<String>

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun download() {
        val url = "https://github.com/yt-dlp/yt-dlp/releases/download/${version.get()}/yt-dlp"
        val bytes = URI(url).toURL().openStream().use { it.readBytes() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(hash == sha256.get()) { "El SHA-256 de yt-dlp no coincide: $hash" }
        output.get().dir("raw").asFile.apply { mkdirs() }.resolve("ytdlp").writeBytes(bytes)
    }
}

val copyWebApp = tasks.register<CopyWebApp>("copyWebApp") {
    page = rootProject.file("../index.html")
    icons = rootProject.file("../icons")
}
val downloadYtDlp = tasks.register<DownloadYtDlp>("downloadYtDlp") {
    version = ytDlpVersion
    sha256 = ytDlpSha256
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(copyWebApp, CopyWebApp::output)
    variant.sources.res?.addGeneratedSourceDirectory(downloadYtDlp, DownloadYtDlp::output)
}
