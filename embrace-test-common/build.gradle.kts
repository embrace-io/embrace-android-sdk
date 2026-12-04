plugins {
    id("embrace-jvm-conventions")
}

dependencies {
    implementation(project(":embrace-android-payload"))
    api(project(":embrace-android-infra"))
    implementation(platform(libs.okhttp.bom))
    implementation(libs.mockwebserver)
    // Only EmbraceGlobalConfigProvider needs Robolectric, and every module that runs Robolectric tests declares it
    // itself. Exporting it would put it on device test classpaths, where it breaks GrantPermissionRule.
    compileOnly(libs.robolectric)
    api(libs.okio)
    api(libs.okio.fakefilesystem)
}
