plugins {
    application
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.slf4j.api)
    implementation(libs.duckdb.jdbc)
    implementation(libs.commons.csv)
    implementation(platform(libs.langchain4j.bom))
    implementation(libs.langchain4j.core)
    implementation(libs.langchain4j)
    implementation(libs.langchain4j.tika)
    implementation(libs.langchain4j.jsoup)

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
