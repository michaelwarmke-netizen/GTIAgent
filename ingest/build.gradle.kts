plugins {
    application
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.duckdb:duckdb_jdbc:2.0.1.0")
    implementation("org.apache.commons:commons-csv:1.13.0")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

application {
    mainClass.set("com.govtech.intel.ingest.IngestMainKt")
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
