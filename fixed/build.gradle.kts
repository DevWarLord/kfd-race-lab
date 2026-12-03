plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin { jvmToolchain(25) }

dependencies {
    implementation(libs.coroutines)
}

application {
    // ./gradlew :fixed:run печатает обычный и прерванные импорты (вывод приведён в README)
    mainClass.set("lab.fixed.importer.DemoKt")
}
