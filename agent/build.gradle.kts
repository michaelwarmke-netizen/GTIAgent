plugins {
    application
    alias(libs.plugins.ksp)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.google.adk.core)
    implementation(libs.google.adk.webserver)
    implementation(libs.ktor.server.core)
    implementation(libs.google.genai)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    ksp(libs.google.adk.processor)

    testImplementation(project(":mcp-server"))
    testImplementation(project(":ingest"))
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
}

application {
    mainClass.set("com.govtech.intel.agent.AgentMainKt")
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("live", "integration", "smoke-eval", "full-eval")
    }
}

tasks.register<Test>("integrationTest") {
    description = "Runs full-stack offline mocked-LLM integration tests."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("integration")
    }
    testLogging {
        events("passed", "skipped", "failed")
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

tasks.register<Test>("smokeEval") {
    description = "Runs fast offline high-signal smoke evaluation suite (100% pass gate)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("smoke-eval")
    }
    testLogging {
        events("passed", "skipped", "failed")
    }
}

tasks.register<Test>("fullEval") {
    description = "Runs comprehensive offline scored evaluation suite and writes JSON/Markdown scorecards."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    project.findProperty("fullEvalMinScore")?.toString()?.let { systemProperty("fullEvalMinScore", it) }
    systemProperty("fullEvalReportDir", rootProject.layout.buildDirectory.dir("reports/eval/full").get().asFile.absolutePath)
    useJUnitPlatform {
        includeTags("full-eval")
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
