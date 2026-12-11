plugins {
    kotlin("jvm") version "2.3.21" apply false
    kotlin("plugin.serialization") version "2.3.21" apply false
}

allprojects {
    group = "com.govtech.intel"
    version = "0.1.0"
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jetbrains.kotlin.plugin.serialization")

    tasks.withType<Test> {
        useJUnitPlatform()
    }
}

tasks.register("mcpVerify") {
    description = "Runs live local MCP security and failure verification tests."
    group = "verification"
    dependsOn(":agent:mcpVerify")
}

tasks.register("liveEval") {
    description = "Runs Tier 2 live Gemini + local MCP evaluation trajectories."
    group = "verification"
    dependsOn(":agent:liveEval")
}
