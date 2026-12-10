import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `kotlin-dsl`
}

repositories {
    google {
        content {
            includeGroupByRegex("androidx\\..*")
            includeGroupByRegex("com\\.android(\\..*)?")
            includeGroupByRegex("com\\.google\\.android\\..*")
            includeGroupByRegex("com\\.google\\.firebase(\\..*)?")
            includeGroupByRegex("com\\.google\\.gms(\\..*)?")
            includeGroup("com.google.testing.platform")
        }
    }
    mavenCentral()
}

dependencies {
    implementation(gradleApi())
    implementation(libs.kotlin.gradle.plugin)
    implementation(libs.agp)
    implementation(libs.detekt.gradle.plugin)
    implementation(libs.dokka.gradle.plugin)
    implementation(libs.vanniktech.maven.publish)
    implementation(libs.kover)
    implementation(libs.kotlinpoet)
    implementation(libs.snakeyaml)

    testImplementation(libs.junit)
    testImplementation(libs.json.schema.validator)
}

gradlePlugin {
    plugins {
        register("embraceCommonConventions") {
            id = "embrace-common-conventions"
            implementationClass = "io.embrace.gradle.EmbraceCommonConventionsPlugin"
        }
        register("embraceJvmConventions") {
            id = "embrace-jvm-conventions"
            implementationClass = "io.embrace.gradle.EmbraceJvmConventionsPlugin"
        }
    }
}

// ensure the Kotlin + Java compilers both use the same language level.
project.tasks.withType(JavaCompile::class.java).configureEach {
    sourceCompatibility = JavaVersion.VERSION_17.toString()
    targetCompatibility = JavaVersion.VERSION_17.toString()
}

// ensure the Kotlin + Java compilers both use the same language level.
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}
