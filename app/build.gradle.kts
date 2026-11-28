import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Version comes from -PappVersion=1.2.3 (used by GitHub Actions), default below.
val appVersion: String = (project.findProperty("appVersion") as String?) ?: "1.0.0"
require(Regex("""\d{1,3}\.\d{1,2}\.\d{1,2}""").matches(appVersion)) {
    "appVersion must look like 1.2.3 with minor/patch 0-99 (got $appVersion)"
}
val appVersionCode: Int = appVersion.split(".").map { it.toIntOrNull() ?: 0 }
    .let { p -> (p.getOrElse(0) { 0 } * 10000) + (p.getOrElse(1) { 0 } * 100) + p.getOrElse(2) { 0 } }

// Signing: keystore.properties locally, or environment variables in CI.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(key: String, env: String): String? =
    keystoreProps.getProperty(key) ?: System.getenv(env)

android {
    namespace = "com.sithpong.pdfreader"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.sithpong.pdfreader"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersion
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "GITHUB_OWNER", "\"SithpongRin\"")
        buildConfigField("String", "GITHUB_REPO", "\"PDF-Reader\"")
    }

    signingConfigs {
        create("release") {
            val storePath = signingValue("storeFile", "SIGNING_STORE_FILE")
            if (storePath != null) {
                storeFile = rootProject.file(storePath)
                storePassword = signingValue("storePassword", "SIGNING_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "SIGNING_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val cfg = signingConfigs.getByName("release")
            if (cfg.storeFile != null) signingConfig = cfg
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

// KaTeX (math rendering for AI answers) comes from Maven Central as a WebJar and is copied
// into the app's assets at build time: katex.min.js, katex.min.css and the woff2 fonts.
val katex: Configuration by configurations.creating { isTransitive = false }
val katexAssets = layout.buildDirectory.dir("generated/katexAssets")
val copyKatex by tasks.registering(Copy::class) {
    from({ zipTree(katex.singleFile) }) {
        include("**/dist/katex.min.js", "**/dist/katex.min.css", "**/dist/fonts/*.woff2")
        eachFile {
            val segs = relativePath.segments
            val dist = segs.indexOf("dist")
            relativePath = RelativePath(true, *segs.drop(dist + 1).toTypedArray())
        }
        includeEmptyDirs = false
    }
    into(katexAssets.map { it.dir("katex") })
}
android.sourceSets.getByName("main").assets.srcDir(katexAssets)
tasks.named("preBuild") { dependsOn(copyKatex) }

dependencies {
    katex("org.webjars.npm:katex:0.16.22")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // Camera document scanner (multi-page, auto crop) from Google Play services.
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
