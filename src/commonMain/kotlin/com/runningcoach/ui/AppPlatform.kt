package com.runningcoach.ui

/** Where the desktop app is downloaded. */
internal const val DESKTOP_DOWNLOAD = "https://github.com/CloudyDino/RunningCoach/releases"

/** The web app's privacy page, beside it. */
internal const val PRIVACY_PAGE = "privacy.html"

/** The note a platform that is not the everyday one shows with its pages. */
internal const val DESKTOP_RECOMMENDED = "For everyday use, the desktop app is recommended."

/**
 * What a platform says about itself in the shared shell: the sign-in form's [keyHelp] and [connectingHelp], where it
 * keeps local data ([aboutLocation], [removeDetail]), and, where the platform is not the everyday one, the [note]
 * recommending it with the [downloadUrl] and [privacyUrl] links shown beside every page. A platform without them shows
 * none.
 */
data class PlatformChrome(
    val keyHelp: String,
    val connectingHelp: String,
    val aboutLocation: String,
    val removeDetail: String,
    val note: String? = null,
    val downloadUrl: String? = null,
    val privacyUrl: String? = null,
    val showUpdatedAt: Boolean = false,
)

/**
 * A platform's services the shared app reads: its [chrome], the [display] choices' store and its [log]. Sign-in, the
 * session and its write safety come with the session the platform's sign-in opens.
 */
internal class AppPlatform(
    val chrome: PlatformChrome,
    val display: DisplayStore,
    val log: (String) -> Unit,
    internal val connected: ConnectedSessionFactory,
)
