plugins {
    java
}

group = "com.github.vanes430"
version = "1.0.0"
description = "ZenStart - auto-updating launcher/supervisor for server.jar (fetches the latest build from GitHub Releases)"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.jar {
    archiveBaseName.set("ZenStart")
    manifest {
        attributes["Main-Class"] = "com.github.vanes430.zenstart.Main"
        attributes["Implementation-Title"] = "ZenStart"
        attributes["Implementation-Version"] = project.version
        attributes["Implementation-Vendor"] = "vanes430"
    }
    // Reproducible-ish artifacts: fixed timestamps are not required, keep defaults.
}
