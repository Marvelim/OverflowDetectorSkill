plugins {
    java
    application
}

group = "soc"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("net.pascal-lab:tai-e:0.5.4")
}

application {
    mainClass.set("soc.Main")
}

sourceSets {
    main {
        java.setSrcDirs(listOf("src"))
    }
    test {
        java.setSrcDirs(listOf("tests"))
    }
}

tasks.withType<JavaCompile> {
    options.release.set(17)
    options.encoding = "UTF-8"
}

tasks.register<JavaExec>("selfTest") {
    group = "verification"
    description = "Runs end-to-end synthetic unit tests against Stage 1 and Stage 2"
    dependsOn("testClasses")
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("soc.SelfTest")
    args(sourceSets.test.get().output.classesDirs.asPath)
}

tasks.test {
    enabled = false
}

tasks.named("check") {
    dependsOn("selfTest")
}

tasks.register<Jar>("fatJar") {
    group = "build"
    description = "Builds a standalone executable fat JAR at build/OverflowDetector.jar"
    archiveFileName.set("OverflowDetector.jar")
    destinationDirectory.set(layout.buildDirectory)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes["Main-Class"] = application.mainClass.get()
    }
    from(sourceSets.main.get().output)
    from(
        configurations.runtimeClasspath.get().map { file ->
            if (file.isDirectory) file else zipTree(file).matching {
                exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
            }
        }
    )
}
