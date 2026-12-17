plugins {
    application
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.duckdb.jdbc)
    implementation(libs.commons.csv)
    implementation(libs.langchain4j.core)
    implementation(libs.langchain4j)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
}

application {
    mainClass.set("com.govtech.intel.ingest.IngestMainKt")
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
