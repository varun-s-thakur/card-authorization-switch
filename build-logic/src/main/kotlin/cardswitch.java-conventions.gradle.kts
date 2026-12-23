import net.ltgt.gradle.errorprone.errorprone

// Build settings shared by every module. See docs/design.md section 7.
plugins {
    java
    id("com.diffplug.spotless")
    id("net.ltgt.errorprone")
}

// Precompiled script plugins get no generated `libs` accessor, so the catalog is looked up by name.
val libs = the<VersionCatalogsExtension>().named("libs")

fun lib(alias: String) = libs.findLibrary(alias).orElseThrow()

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

dependencies {
    errorprone(lib("errorprone-core"))
    testImplementation(platform(lib("junit-bom")))
    testImplementation(lib("junit-jupiter"))
    testImplementation(lib("assertj-core"))
    testRuntimeOnly(lib("junit-platform-launcher"))
}

spotless {
    java { googleJavaFormat(libs.findVersion("google-java-format").orElseThrow().requiredVersion) }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 25
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
    options.errorprone.disableWarningsInGeneratedCode = true
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    jvmArgs("-Duser.timezone=UTC")
    // Gradle does not pass its own -D properties on to the test JVM.
    providers.systemProperty("fuzz.seed").orNull?.let { systemProperty("fuzz.seed", it) }
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// The programs run in UTC too, not only the tests.
plugins.withType<ApplicationPlugin> {
    configure<JavaApplication> { applicationDefaultJvmArgs = listOf("-Duser.timezone=UTC") }
}
