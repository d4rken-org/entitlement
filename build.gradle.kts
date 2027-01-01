import com.android.build.api.dsl.LibraryExtension

plugins {
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
}

// JitPack sets VERSION to the tag it builds.
val libraryVersion = providers.gradleProperty("version")
    .orElse(providers.environmentVariable("VERSION"))
    .getOrElse("dev")

allprojects {
    group = "com.github.d4rken-org.entitlement"
    version = libraryVersion
}

subprojects {
    plugins.withId("java-library") {
        pluginManager.apply("maven-publish")
        extensions.configure<JavaPluginExtension> { withSourcesJar() }
        extensions.configure<PublishingExtension> {
            publications.create<MavenPublication>("release") {
                from(components["java"])
                describe()
            }
        }
    }
    plugins.withId("com.android.library") {
        pluginManager.apply("maven-publish")
        extensions.configure<LibraryExtension> {
            publishing {
                singleVariant("release") { withSourcesJar() }
            }
        }
        // The release component exists only once AGP has evaluated the module.
        afterEvaluate {
            extensions.configure<PublishingExtension> {
                publications.create<MavenPublication>("release") {
                    from(components["release"])
                    describe()
                }
            }
        }
    }
}

fun MavenPublication.describe() = pom {
    name = "Entitlement - ${artifactId}"
    description = "Shared Play billing and Pro entitlement for d4rken-org apps"
    url = "https://github.com/d4rken-org/entitlement"
    licenses {
        license {
            name = "GNU General Public License v3.0"
            url = "https://www.gnu.org/licenses/gpl-3.0.html"
        }
    }
    scm {
        url = "https://github.com/d4rken-org/entitlement"
        connection = "scm:git:https://github.com/d4rken-org/entitlement.git"
    }
}
