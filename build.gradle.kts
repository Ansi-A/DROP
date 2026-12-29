import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.CommonExtension
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

val bannedDependencyPrefixes = listOf(
    "com.google.android.gms",
    "com.google.firebase",
    "com.google.android.play",
    "com.google.ads",
    "androidx.ads",
    "com.facebook",
    "com.appsflyer",
    "com.adjust",
    "com.mixpanel",
    "com.amplitude",
    "io.sentry",
    "com.bugsnag",
    "com.crashlytics",
    "com.flurry",
    "com.unity3d.ads",
    "com.applovin",
    "com.ironsource",
    "com.google.dagger",
    "io.insert-koin",
    "androidx.room",
    "io.realm",
    "io.flutter",
)

val pureKotlinModules = setOf(":core-protocol", ":core-transport", ":core-engine", ":desktop")

subprojects {
    val sub = this
    tasks.register("verifyHygiene") {
        group = "verification"
        description = "Verifies DROP v1 SDK versions, pure-Kotlin boundaries, and zero-analytics/zero-GMS dependency hygiene for ${sub.path}."

        doLast {
            val violations = mutableListOf<String>()
            val path = sub.path
            val isPureKotlin = path in pureKotlinModules

            // 1. Pure Kotlin modules must not apply any Android plugin
            if (isPureKotlin) {
                if (sub.plugins.hasPlugin("com.android.library") || sub.plugins.hasPlugin("com.android.application")) {
                    violations += "$path must remain pure Kotlin/JVM with zero Android plugins"
                }
            }

            // 2. Android SDK & release shrinking hygiene
            val androidCommon = sub.extensions.findByType(CommonExtension::class.java)
            if (androidCommon != null) {
                val minSdk = androidCommon.defaultConfig.minSdk
                if (minSdk == null || minSdk < 26) {
                    violations += "$path has minSdk=$minSdk; required minSdk >= 26"
                }
            }

            val androidApp = sub.extensions.findByType(ApplicationExtension::class.java)
            if (androidApp != null) {
                val release = androidApp.buildTypes.findByName("release")
                if (release == null || !release.isMinifyEnabled || !release.isShrinkResources) {
                    violations += "$path release build must enable isMinifyEnabled and isShrinkResources"
                }
            }

            // 3. Declared + resolved dependency scan across configurations
            val inspectedConfigs = mutableListOf<String>()
            var resolvedModuleCount = 0

            sub.configurations.forEach { config ->
                config.dependencies.forEach { dep ->
                    val group = dep.group ?: return@forEach
                    val coord = "$group:${dep.name}"
                    if (bannedDependencyPrefixes.any { group.startsWith(it) }) {
                        violations += "$path [${config.name}] declares banned dependency: $coord"
                    }
                    if (isPureKotlin && (group.startsWith("android.") || group.startsWith("androidx.") || group.startsWith("com.android."))) {
                        violations += "$path [${config.name}] must not depend on Android artifact: $coord"
                    }
                }

                val isMainClasspath = config.isCanBeResolved && (
                    config.name == "compileClasspath" ||
                        config.name == "runtimeClasspath" ||
                        config.name.endsWith("DebugCompileClasspath") ||
                        config.name.endsWith("DebugRuntimeClasspath") ||
                        config.name.endsWith("ReleaseCompileClasspath") ||
                        config.name.endsWith("ReleaseRuntimeClasspath") ||
                        config.name == "debugCompileClasspath" ||
                        config.name == "debugRuntimeClasspath" ||
                        config.name == "releaseCompileClasspath" ||
                        config.name == "releaseRuntimeClasspath"
                    )

                if (isMainClasspath) {
                    inspectedConfigs += config.name
                    config.incoming.resolutionResult.allComponents.forEach { component ->
                        val id = component.id
                        if (id is ModuleComponentIdentifier) {
                            resolvedModuleCount++
                            val coord = "${id.group}:${id.module}:${id.version}"
                            if (bannedDependencyPrefixes.any { id.group.startsWith(it) }) {
                                violations += "$path [${config.name}] resolves banned transitive dependency: $coord"
                            }
                            if (isPureKotlin && (id.group.startsWith("android.") || id.group.startsWith("androidx.") || id.group.startsWith("com.android."))) {
                                violations += "$path [${config.name}] resolves Android transitive dependency: $coord"
                            }
                        }
                    }
                }
            }

            if (inspectedConfigs.isEmpty()) {
                violations += "$path found no resolvable compile/runtime classpaths to inspect"
            }

            if (violations.isNotEmpty()) {
                throw GradleException(
                    "DROP hygiene check FAILED for $path (${violations.size} violation(s)):\n" +
                        violations.joinToString(separator = "\n") { " - $it" },
                )
            }

            logger.lifecycle(
                "DROP hygiene PASSED for $path (configs=${inspectedConfigs.joinToString(",")}, resolvedModules=$resolvedModuleCount)",
            )
        }
    }
}

tasks.register("verifyHygiene") {
    group = "verification"
    description = "Runs DROP v1 SDK and dependency hygiene verification across all modules."
    dependsOn(subprojects.map { "${it.path}:verifyHygiene" })
}
