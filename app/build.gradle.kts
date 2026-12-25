import com.android.build.gradle.internal.dsl.NdkOptions
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties
import com.android.build.api.instrumentation.InstrumentationScope
import java.security.MessageDigest
import com.jeerovan.buildlogic.FrameworkCompatibilityTransform
import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.InstrumentationParameters
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.ClassContext
import org.objectweb.asm.ClassVisitor
import com.jeerovan.buildlogic.VerifyRoomImplementations
import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.variant.ScopedArtifacts

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    id("com.google.gms.google-services")
    id("com.google.firebase.crashlytics")
}

// Keep the AGP-dependent adapter in this script's plugin classloader. Putting
// AGP APIs on buildSrc's parent classpath breaks KSP's internal AGP type checks.
abstract class FrameworkCompatibilityVisitor : AsmClassVisitorFactory<InstrumentationParameters.None> {
    override fun isInstrumentable(classData: ClassData) =
        FrameworkCompatibilityTransform.shouldInstrument(classData.className)
    override fun createClassVisitor(classContext: ClassContext, nextClassVisitor: ClassVisitor): ClassVisitor =
        FrameworkCompatibilityTransform.visitor(nextClassVisitor)
}

androidComponents {
    onVariants(selector().all()) { variant ->
        // Includes AndroidX and Kotlin-inlined app calls. The visitor only redirects
        // exact API signatures; operand types/stack frames remain unchanged.
        variant.instrumentation.transformClassesWith(
            FrameworkCompatibilityVisitor::class.java, InstrumentationScope.ALL
        ) {}
        val capitalizedName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val verifyRoom = tasks.register<VerifyRoomImplementations>("verify${capitalizedName}RoomImplementations") {
            implementationNames.set(listOf(
                "com.jeerovan.comfer.data.ComferDatabase_Impl",
                "com.jeerovan.comfer.notes.NotesDatabase_Impl",
                "com.jeerovan.comfer.tasks.TaskDatabase_Impl",
                "com.jeerovan.comfer.journals.JournalDatabase_Impl",
            ))
        }
        variant.artifacts.forScope(ScopedArtifacts.Scope.PROJECT).use(verifyRoom).toGet(
            ScopedArtifact.CLASSES, VerifyRoomImplementations::getJars, VerifyRoomImplementations::getDirectories
        )
        tasks.matching { it.name == "package$capitalizedName" || it.name == "package${capitalizedName}Bundle" }
            .configureEach { dependsOn(verifyRoom) }
    }
}

val jksProperties = Properties().apply {
    val propertiesFile = rootProject.file("jks-key.properties")
    if (propertiesFile.isFile) {
        propertiesFile.inputStream().use(::load)
    }
}

fun releaseSigningValue(
    jksProperty: String,
    gradleProperty: String,
    environmentVariable: String,
): String? = jksProperties.getProperty(jksProperty)?.takeIf { it.isNotBlank() }
    ?: providers.gradleProperty(gradleProperty).orNull?.takeIf { it.isNotBlank() }
    ?: providers.environmentVariable(environmentVariable).orNull?.takeIf { it.isNotBlank() }

val releaseStoreFile = releaseSigningValue(
    "storeFile",
    "comferUploadStoreFile",
    "COMFER_UPLOAD_STORE_FILE",
)
val releaseStorePassword = releaseSigningValue(
    "storePassword",
    "comferUploadStorePassword",
    "COMFER_UPLOAD_STORE_PASSWORD",
)
val releaseKeyAlias = releaseSigningValue(
    "keyAlias",
    "comferUploadKeyAlias",
    "COMFER_UPLOAD_KEY_ALIAS",
)
val releaseKeyPassword = releaseSigningValue(
    "keyPassword",
    "comferUploadKeyPassword",
    "COMFER_UPLOAD_KEY_PASSWORD",
)
val releaseSigningCredentials = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
)
val configuredReleaseSigningCredentials = releaseSigningCredentials.count { !it.isNullOrBlank() }
require(
    configuredReleaseSigningCredentials == 0 ||
        configuredReleaseSigningCredentials == releaseSigningCredentials.size,
) {
    "Configure all four Comfer upload signing values or none of them"
}
val hasReleaseSigningCredentials = configuredReleaseSigningCredentials ==
    releaseSigningCredentials.size
if (hasReleaseSigningCredentials) {
    require(rootProject.file(requireNotNull(releaseStoreFile)).isFile) {
        "Configured Comfer upload keystore does not exist"
    }
}

// Opt-in only. The two profiles share a QA sandbox and never use a release session.
val jeeroQaProfile = providers.gradleProperty("jeeroQaProfile").orNull
val jeeroQaOrigin = providers.gradleProperty("jeeroQaOrigin").orNull
if (jeeroQaProfile != null || jeeroQaOrigin != null) {
    require(jeeroQaProfile == "v1" || jeeroQaProfile == "pilot") { "Select jeeroQaProfile=v1 or pilot" }
    require(jeeroQaOrigin != null && (jeeroQaOrigin == "https://probe.invalid" ||
        Regex("""https://jeero-pq-[a-f0-9]{12}-auth\.[a-z0-9-]+\.workers\.dev""").matches(jeeroQaOrigin))) {
        "Select a dedicated Jeero QA origin"
    }
}

android {
    sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")
    namespace = "com.jeerovan.comfer"
    compileSdk = 37
    ndkVersion = "29.0.14206865"
    defaultConfig {
        applicationId = "com.jeerovan.comfer"
        buildConfigField("String", "JEERO_SIGNING_PROFILE", "\"v1\"")
        buildConfigField("String", "JEERO_AUTH_ORIGIN", "\"https://auth.jeero.one\"")
        minSdk = 24
        targetSdk = 37
        buildConfigField("boolean", "COMFER_JOURNAL_SYNC", providers.gradleProperty("comferJournalSync").orElse("false").get().toBooleanStrict().toString())
        buildConfigField("boolean", "COMFER_LAYOUT_SYNC", providers.gradleProperty("comferLayoutSync").orElse("false").get().toBooleanStrict().toString())
        buildConfigField("boolean", "COMFER_JOURNAL_READER", providers.gradleProperty("comferJournalReader").orElse("false").get().toBooleanStrict().toString())
        buildConfigField("boolean", "COMFER_TASK_SYNC", providers.gradleProperty("comferTaskSync").orElse("false").get().toBooleanStrict().toString())
        buildConfigField("boolean", "COMFER_BETA_BILLING", providers.gradleProperty("comferBetaBilling").orElse("false").get().toBooleanStrict().toString())
        versionCode = 67
        versionName = "67.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    bundle {
        language {
            // The in-app picker must work immediately, including offline, for
            // languages that were not selected when Play installed the app.
            enableSplit = false
        }
    }
    signingConfigs {
        if (hasReleaseSigningCredentials) {
            create("release") {
                storeFile = rootProject.file(requireNotNull(releaseStoreFile))
                storePassword = requireNotNull(releaseStorePassword)
                keyAlias = requireNotNull(releaseKeyAlias)
                keyPassword = requireNotNull(releaseKeyPassword)
            }
        }
    }

    buildTypes {
        if (jeeroQaProfile != null) {
            create("jeeroQa") {
                initWith(getByName("debug"))
                // Session storage is app-private. Separate QA hosts, but keep the same
                // sandbox across v1, pilot and rollback for a given issuer.
                val host = requireNotNull(jeeroQaOrigin)
                applicationIdSuffix = if (host == "https://probe.invalid") ".jeeroqa" else {
                    val digest = MessageDigest.getInstance("SHA-256").digest(host.toByteArray())
                    ".jeeroqa.run" + digest.take(12).joinToString("") { "%02x".format(it) }
                }
                versionNameSuffix = "-jeero-qa"
                matchingFallbacks += listOf("debug")
                buildConfigField("String", "JEERO_SIGNING_PROFILE", "\"$jeeroQaProfile\"")
                buildConfigField("String", "JEERO_AUTH_ORIGIN", "\"$jeeroQaOrigin\"")
            }
        }
        create("notificationTest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".notificationtest"
            manifestPlaceholders["qaHomeRole"] = providers.gradleProperty("qaHomeRole")
                .orElse("false").get().toBooleanStrict().toString()
            manifestPlaceholders["restoreWidgetFixture"] = providers.gradleProperty("restoreWidgetFixture")
                .orElse("false").get().toBooleanStrict().toString()
            versionNameSuffix = "-notification-test"
            matchingFallbacks += listOf("debug")
        }
        release {
            if (hasReleaseSigningCredentials) {
                signingConfig = signingConfigs.getByName("release")
            }
            // Enables code-related app optimization.
            isMinifyEnabled = true
            // Enables resource shrinking.
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            ndk {
                debugSymbolLevel = NdkOptions.DebugSymbolLevel.SYMBOL_TABLE.toString()
            }
        }
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            isDebuggable = false
        }
    }
    testBuildType = providers.gradleProperty("comferTestBuildType").getOrElse("debug")
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

// The isolated, debug-signed device harness must not use production Firebase.
tasks.configureEach {
    if (name == "processNotificationTestGoogleServices" || name == "processJeeroQaGoogleServices") enabled = false
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    implementation("com.google.ai.edge.litert:litert:2.2.0")
    implementation("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
    implementation("com.google.android.gms:play-services-location:19.0.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation(libs.purchases)
    implementation(libs.app.update)
    implementation(libs.app.update.ktx)
    implementation(libs.androidx.ui.text.google.fonts)
    implementation("com.google.crypto.tink:tink-android:1.21.0")
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.palette.ktx)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material)
    implementation(libs.material.icons.extended)
    implementation(libs.coil.compose)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.reorderable)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.androidx.animation.core)
    implementation(libs.androidx.foundation)
    implementation(libs.androidx.ui.text)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.datastore.core)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.appcompat)
    implementation("net.zetetic:sqlcipher-android:4.21.0")
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.analytics)
    implementation(libs.firebase.crashlytics)
    ksp(libs.androidx.room.compiler)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.json:json:20180813")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
    "notificationTestImplementation"(libs.androidx.ui.test.manifest)
}
