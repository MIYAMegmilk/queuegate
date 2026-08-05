plugins {
    java
}

group = "com.syatiku.queuegate"
version = "2.1.0"

// ディレクトリ名が queuegate なので、そのままだと queuegate-2.0.0.jar になる。
// 本番の plugins/ に並ぶ名前を QueueGate に揃える。
base {
    archivesName.set("QueueGate")
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:1.21.8-R0.1-SNAPSHOT")
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}
