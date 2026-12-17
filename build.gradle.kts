import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

allprojects {
    group = "com.govtech.intel"
    version = "0.1.0"
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jetbrains.kotlin.plugin.serialization")

    tasks.withType<JavaCompile>().configureEach {
        options.release.set(21)
    }

    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}

tasks.register("mcpVerify") {
    description = "Runs live local MCP security and failure verification tests."
    group = "verification"
    dependsOn(":agent:mcpVerify")
}

tasks.register("integrationTest") {
    description = "Runs full-stack offline mocked-LLM integration tests."
    group = "verification"
    dependsOn(":agent:integrationTest")
}

tasks.register("liveEval") {
    description = "Runs Tier 2 live Gemini + local MCP evaluation trajectories."
    group = "verification"
    dependsOn(":agent:liveEval")
}
