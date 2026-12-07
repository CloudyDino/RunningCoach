package com.runningcoach.data

/** Application identity sent to intervals.icu. */
object AppInfo {
    /** Also names the app-data directory, so renaming it moves where existing users' data is found. */
    const val NAME = "RunningCoach"

    /** Must equal `app` in gradle/libs.versions.toml (checked by VersionCatalogTest). */
    const val VERSION = "1.0.0"
    const val USER_AGENT = "$NAME/$VERSION"
}
