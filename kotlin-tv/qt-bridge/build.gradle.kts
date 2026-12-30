plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core")) { exclude(group = "org.json") }
    compileOnly("org.json:json:20240303") // Android provides it.
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

tasks.register<Sync>("qtJars") {
    from(tasks.named("jar"))
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("qt-jars"))
}
