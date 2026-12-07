package io.embrace.android.embracesdk.internal.envelope.resource

import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import io.embrace.android.embracesdk.internal.utils.VersionChecker

/**
 * Where the app was installed from, as the OS reports it.
 *
 * @param installerPackageName the package that installed the app, e.g. `com.android.vending` for Google Play.
 * @param initiatingPackageName (API 30+) the package that started the install, only set when it differs from
 * [installerPackageName].
 * @param packageSource (API 33+) the `PackageInstaller.PACKAGE_SOURCE_*` value, only set when it isn't
 * `PACKAGE_SOURCE_UNSPECIFIED`.
 */
data class InstallSource(
    val installerPackageName: String?,
    val initiatingPackageName: String?,
    val packageSource: Int?,
)

/**
 * Reads the install source of [packageName]. A package querying itself needs no permission. Makes a binder call,
 * so call it off the main thread.
 */
fun readInstallSource(
    packageManager: PackageManager,
    packageName: String,
    versionChecker: VersionChecker,
): InstallSource {
    if (versionChecker.isAtLeast(Build.VERSION_CODES.R)) {
        val info = runCatching { packageManager.getInstallSourceInfo(packageName) }.getOrNull()
        if (info != null) {
            val installer = info.installingPackageName
            val packageSource = if (versionChecker.isAtLeast(Build.VERSION_CODES.TIRAMISU)) {
                info.packageSource.takeIf { it != PackageInstaller.PACKAGE_SOURCE_UNSPECIFIED }
            } else {
                null
            }
            return InstallSource(
                installerPackageName = installer,
                initiatingPackageName = info.initiatingPackageName?.takeIf { it != installer },
                packageSource = packageSource,
            )
        }
    }
    @Suppress("DEPRECATION")
    val installer = runCatching { packageManager.getInstallerPackageName(packageName) }.getOrNull()
    return InstallSource(installerPackageName = installer, initiatingPackageName = null, packageSource = null)
}
