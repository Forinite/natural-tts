plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

dependencies {
    implementation(project(":core"))
    implementation("javazoom:jlayer:1.0.1")
}

application {
    mainClass.set("com.example.naturaltts.desktop.MainKt")
}

// Collects desktop.jar + all dependency jars into build/dist (input for jpackage).
tasks.register<Copy>("stageDist") {
    dependsOn(tasks.jar)
    from(tasks.jar)
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("dist"))
}
