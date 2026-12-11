plugins {
    application
    id("com.google.devtools.ksp") version "2.3.6"
}

dependencies {
    implementation(project(":core"))
    implementation("com.google.adk:google-adk-kotlin-core:2.0.0")
    implementation("com.google.adk:google-adk-kotlin-webserver:2.0.0")
    implementation("io.ktor:ktor-server-core:3.5.2")
    implementation("com.google.genai:google-genai:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    ksp("com.google.adk:google-adk-kotlin-processor:2.0.0")

    testImplementation(project(":mcp-server"))
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

application {
    mainClass.set("com.govtech.intel.agent.AgentMainKt")
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("live")
    }
}

tasks.register<Test>("mcpVerify") {
    description = "Runs live local MCP security and failure verification tests against gti-patent-mcp-server."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("mcp-verify")
    }
    testLogging {
        events("passed", "skipped", "failed", "standardOut")
    }
}

tasks.register<Test>("liveEval") {
    description = "Runs Tier 2 live Gemini + local MCP evaluation trajectories."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    systemProperty("liveEvalStrict", project.findProperty("liveEvalStrict")?.toString() ?: "false")
    useJUnitPlatform {
        includeTags("live")
    }
    testLogging {
        events("passed", "skipped", "failed", "standardOut")
    }
}
