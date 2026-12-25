import java.nio.file.Files
import java.util.zip.ZipFile

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    `maven-publish`
}

group = "io.github.frank97129"
version = providers.gradleProperty("cocosSdkVersion").get()
val sdkArtifact = "cocos-sdk"
val mavenDirectory = rootProject.file("maven")

val engine = file(providers.gradleProperty("cocosNative")
    .orElse("D:/CocosEditor/Creator/3.8.7/resources/resources/3d/engine/native").get())
val platform = engine.resolve("cocos/platform/android")
val bootstrap = rootProject.file("creator/build/android/data")
val library = file("engine-libs/arm64-v8a/libcocos.so")
val engineSources = layout.buildDirectory.dir("creator-android")

val prepareEngine by tasks.registering(Sync::class) {
    inputs.file(project.buildFile)
    into(engineSources)
    filteringCharset = "UTF-8"
    from(platform.resolve("java/src")) {
        into("java")
        filesMatching("**/CocosActivity.java") {
            filter { line: String -> line.replace(
                "ApplicationInfo ai = getPackageManager().getApplicationInfo(getPackageName(),",
                "ActivityInfo ai = getPackageManager().getActivityInfo(getComponentName(),"
            ) }
        }
        filesMatching("**/CocosLocalStorage.java") {
            filter { line: String -> line.replace("c.getColumnIndex(", "c.getColumnIndexOrThrow(")
                .replace("Cursor c = mDatabase.rawQuery(sql, new String[]{key});",
                    "try (Cursor c = mDatabase.rawQuery(sql, new String[]{key})) {")
                .replace("Cursor c = mDatabase.rawQuery(sql, null);", "try (Cursor c = mDatabase.rawQuery(sql, null)) {")
                .replace("c.close();", "}") }
        }
        filesMatching("**/CocosHelper.java") {
            filter { line: String ->
                if (line.contains("sVibrateService.vibrate((long)")) ""
                else line.replace("if (sVibrateService != null",
                    "if (GlobalObject.getContext().checkSelfPermission(android.Manifest.permission.VIBRATE) == android.content.pm.PackageManager.PERMISSION_GRANTED && sVibrateService != null")
                    .replace("GlobalObject.getActivity().finish();",
                        "if (GlobalObject.getActivity() instanceof CocosActivity) GlobalObject.getActivity().finish(); else com.cocos.sdk.CocosSdk.INSTANCE.close();")
                    .replace("public static void setKeepScreenOn(boolean keepScreenOn) {",
                        "public static void setKeepScreenOn(boolean keepScreenOn) { if (!(GlobalObject.getActivity() instanceof CocosActivity)) return;")
                    .replace("public static float[] getSafeArea() {",
                        "public static float[] getSafeArea() { if (!(GlobalObject.getActivity() instanceof CocosActivity)) return EngineOptions.getSafeArea();")
            }
        }
        filesMatching("**/Utils.java") {
            filter { line: String -> line.replace("public static void hideVirtualButton() {",
                "public static void hideVirtualButton() { if (!(GlobalObject.getActivity() instanceof CocosActivity)) return;") }
        }
        filesMatching("**/CocosVideoHelper.java") {
            filter { line: String -> line.replace("videoEventListener = null;",
                "while (sVideoViews != null && sVideoViews.size() > 0) _removeVideoView(sVideoViews.keyAt(0)); videoEventListener = null;") }
        }
        filesMatching("**/JsbBridge.java") {
            filter { line: String -> line.replace("static ICallback callback;", "static volatile ICallback callback;")
                .replace("if(JsbBridge.callback != null)", "ICallback target = callback; if (target != null)")
                .replace("callback.onScript(arg0, arg1);", "target.onScript(arg0, arg1);") }
        }
        filesMatching("**/CocosEditBoxActivity.java") {
            filter { line: String -> line.replace("R.string.", "R.string.cocos_sdk_") }
        }
    }
    from(platform.resolve("libcocos2dx/src/main/res")) {
        into("res")
        filesMatching("**/strings.xml") {
            filter { line: String -> line.replace("<string name=\"", "<string name=\"cocos_sdk_")
                .replace(" translatable=\"false\"", "") }
        }
    }
}

tasks.named("preBuild") { dependsOn(prepareEngine) }

android {
    // Creator's Android bridge uses R and BuildConfig in this package.
    namespace = "com.cocos.lib"
    compileSdk = 36
    ndkVersion = "27.0.12077973"

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures { buildConfig = true }
    publishing { singleVariant("release") }

    sourceSets["main"].apply {
        java.srcDir(engineSources.map { it.dir("java") })
        res.srcDir(engineSources.map { it.dir("res") })
        assets.srcDir(bootstrap)
        jniLibs.srcDir("engine-libs")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

// The native build disables Swappy. Other room game libraries already provide
// these two helper classes, so keep GameActivity and omit the unused helpers.
val gameSdk by tasks.registering(Jar::class) {
    archiveFileName.set("game-sdk.jar")
    destinationDirectory.set(layout.buildDirectory.dir("engine-dependencies"))
    from(zipTree(platform.resolve("java/libs/game-sdk.jar"))) {
        exclude("com/google/androidgamesdk/ChoreographerCallback*.class")
        exclude("com/google/androidgamesdk/SwappyDisplayManager*.class")
    }
}

dependencies {
    implementation(fileTree(platform.resolve("java/libs")) { include("*.jar"); exclude("game-sdk.jar") })
    implementation(files(gameSdk))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
}

tasks.withType<com.android.build.gradle.tasks.BundleAar>().configureEach {
    doFirst {
        check(library.isFile && bootstrap.resolve("main.js").isFile &&
            bootstrap.resolve("application.js").readText().contains("showSplashScreen") &&
            bootstrap.resolve("assets/main/index.js").readText().let {
                it.contains("OPEN_GAME") && it.contains("scriptBundle") && it.contains("Missing local bundle script") &&
                    it.contains("roomSafeArea") && it.contains("GAME_VIEW_INFO_CHANGED") &&
                    it.contains("GAME_LOAD_PARAMS") && it.contains("getGameLoadParams")
            }) {
            "Export the Creator Bootstrap and run tools/build-native.ps1 before packaging"
        }
    }
}

tasks.register<Copy>("deliver") {
    dependsOn("assembleRelease", "testReleaseUnitTest", "lintRelease")
    val archive = layout.buildDirectory.file("outputs/aar/sdk-release.aar")
    from(archive)
    into(rootProject.file("release"))
    rename { "cocos-sdk.aar" }
    doFirst {
        ZipFile(archive.get().asFile).use { aar ->
            val required = listOf("classes.jar", "AndroidManifest.xml", "proguard.txt",
                "jni/arm64-v8a/libcocos.so", "res/values/values.xml", "libs/game-sdk.jar",
                "libs/com.android.vending.expansion.zipfile.jar", "libs/okhttp-3.12.14.jar", "libs/okio-1.15.0.jar")
            for (path in required) check((aar.getEntry(path)?.size ?: 0) > 0) { "Missing $path" }
            for (asset in bootstrap.walkTopDown().filter { it.isFile }) {
                val path = "assets/" + asset.relativeTo(bootstrap).invariantSeparatorsPath
                val entry = checkNotNull(aar.getEntry(path)) { "Missing $path" }
                aar.getInputStream(entry).use { check(it.readBytes().contentEquals(asset.readBytes())) { "Stale $path" } }
            }
        }
    }
}

publishing {
    repositories {
        maven {
            name = "distribution"
            url = mavenDirectory.toURI()
        }
    }
    publications {
        register<MavenPublication>("release") {
            artifactId = sdkArtifact
            afterEvaluate { from(components["release"]) }
            pom {
                name.set("Cocos Android SDK")
                description.set("Android runtime for verified Cocos Creator 3.8.7 resource bundles")
                url.set("https://github.com/Frank97129/cocos")
            }
        }
    }
}

tasks.withType<PublishToMavenRepository>().configureEach {
    dependsOn("deliver")
    doFirst {
        val coordinate = publication
        val directory = coordinate.groupId.replace('.', '/') + "/$sdkArtifact/" + coordinate.version
        val existing = mavenDirectory.resolve("$directory/$sdkArtifact-${coordinate.version}.aar")
        val archive = rootProject.file("release/cocos-sdk.aar")
        check(!existing.exists() || Files.mismatch(existing.toPath(), archive.toPath()) == -1L) {
            "Version ${coordinate.version} already exists. Increase cocosSdkVersion before publishing a changed AAR."
        }
    }
}
