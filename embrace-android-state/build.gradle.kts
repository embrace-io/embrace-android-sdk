plugins {
    id("embrace-prod-jvm-conventions")
}

description = "Embrace Android SDK: State Recorder"

dependencies {
    implementation(project(":embrace-android-infra"))
    implementation(project(":embrace-android-payload"))

    testImplementation(project(":embrace-test-common"))
}
