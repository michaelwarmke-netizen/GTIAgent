plugins {
    application
}

dependencies {
    implementation(project(":core"))
    implementation("com.google.adk:google-adk-kotlin-core:2.0.0")
    implementation("com.google.adk:google-adk-kotlin-webserver:2.0.0")
    implementation("com.google.genai:google-genai:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")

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
