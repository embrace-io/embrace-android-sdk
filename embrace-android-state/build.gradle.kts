plugins {
    id("embrace-prod-jvm-conventions")
}

description = "Embrace Android SDK: State"

dependencies {
    api(project(":embrace-android-infra"))

    testImplementation(project(":embrace-test-common"))
}
