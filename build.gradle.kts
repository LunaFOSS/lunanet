plugins {
    id("com.android.application") version "9.4.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}

val checkSourceHygiene = tasks.register("checkSourceHygiene") {
    group = "verification"
    description = "Rejects raw NUL bytes in source and build files."
    val sources = fileTree(rootDir) {
        include("*.kts", "app/build.gradle.kts", "app/src/**/*.kt", "app/src/**/*.xml",
            "engine/**/*.go", "engine/**/*.c", "engine/*.sh", "tools/*.py", "*.sh",
            ".github/**/*.sh", ".github/**/*.py", ".github/**/*.yml")
    }
    inputs.files(sources).withPathSensitivity(PathSensitivity.RELATIVE)
    doLast {
        val offenders = sources.files.mapNotNull { file ->
            val bytes = file.readBytes()
            val at = bytes.indexOf(0)
            if (at < 0) null else {
                val line = bytes.take(at).count { it == '\n'.code.toByte() } + 1
                "${file.relativeTo(rootDir)}:$line"
            }
        }
        check(offenders.isEmpty()) { "Raw NUL byte in ${offenders.joinToString()}" }
    }
}

tasks.register("check") {
    group = "verification"
    description = "Runs source hygiene, Android JVM tests and release lint."
    dependsOn(checkSourceHygiene, ":app:testDebugUnitTest", ":app:lintRelease")
}
