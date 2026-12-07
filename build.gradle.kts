allprojects {
    group = "io.github.reajason"
    version = "1.0.0"

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
    }
}
