package app.watchman.android.core

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * The apps on this phone by the name on its home screen, so the household picks them by name
 * instead of typing package names (ADR-066). Sent when the list changes. Listing apps wakes the
 * disk and reading names loads each app's resources, so between changes Android is only asked
 * whether anything was installed, updated or removed.
 */
class AppList(private val context: Context, private val state: AppState) {
    private var sequence = -1
    private var sent: String? = null

    data class App(val id: String, val name: String)

    fun sendIfChanged(api: Api) {
        val device = state.pairing?.deviceId ?: return
        try {
            val pm = context.packageManager
            val changed = if (sequence < 0) null else pm.getChangedPackages(sequence)
            if (sent == device && changed == null) return
            val next = changed?.sequenceNumber ?: pm.getChangedPackages(0)?.sequenceNumber ?: 0
            val apps = installed()
            val print = fingerprint(device, apps)
            if (state.appsSent != print) {
                api.apps(apps)
                state.appsSent = print
            }
            sequence = next
            sent = device
        } catch (e: ApiException) {
            // A server from before this list existed: asked again when Watchman next starts.
            if (e.status == 404 || e.status == 405) { sequence = 0; sent = device } else Log.w(TAG, "apps", e)
        } catch (e: Exception) {
            Log.w(TAG, "apps", e)
        }
    }

    private fun installed(): List<App> {
        val pm = context.packageManager
        val open = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return tidy(pm.queryIntentActivities(open, 0).groupBy { it.activityInfo.packageName }.map { (id, icons) ->
            // Google puts both "Google" and "Voice Search" on the home screen: then the app's own name.
            App(id, (if (icons.size == 1) icons[0].loadLabel(pm) else icons[0].activityInfo.applicationInfo.loadLabel(pm)).toString())
        }, context.packageName)
    }

    companion object {
        private const val TAG = "AppList"

        /** One entry per app, without Watchman itself, in an order that does not change by itself. */
        fun tidy(found: List<App>, own: String): List<App> =
            found.filter { it.id != own }.sortedBy { it.id }.distinctBy { it.id }

        /** A new pairing is a new device on the server, so it gets the list again. */
        fun fingerprint(device: String, apps: List<App>): String {
            val text = device + apps.joinToString("") { "\n${it.id}\t${it.name}" }
            return java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }
}
