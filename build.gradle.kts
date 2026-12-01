import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.changelog.markdownToHTML

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
    id("org.jetbrains.changelog")
}

group = "gpu.heater.coder"
version = "1.1.0"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    implementation("com.google.code.gson:gson:2.10.1")

    intellijPlatform {
        intellijIdeaCommunity("2024.1")
        bundledPlugin("com.intellij.java")
        testFramework(TestFrameworkType.Platform)
    }

    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(17)
}

tasks {
    withType<JavaCompile> {
        sourceCompatibility = "17"
        targetCompatibility = "17"
    }
    withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    intellijPlatform {
        pluginConfiguration {
            description = providers.fileContents(layout.projectDirectory.file("README.md"))
                .asText
                .map { text ->
                    val utf8Text = String(text.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
                    val start = "<!-- Plugin description -->"
                    val end = "<!-- Plugin description end -->"
                    val lines = utf8Text.lines()
                    if (!lines.containsAll(listOf(start, end))) {
                        throw GradleException("Plugin description section not found in README.md")
                    }
                    val extracted = lines.subList(lines.indexOf(start) + 1, lines.indexOf(end)).joinToString("\n")
                    markdownToHTML(extracted)
                }
        }
    }
}