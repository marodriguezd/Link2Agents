package com.marodriguezd.enlace.accessibility

import android.content.Context
import android.provider.Settings

/**
 * The accessibility service's real state, in three values — because
 * «not active» conflates two very different situations that the owner
 * sees differently in system Settings (diagnosed on the A059,
 * 23 Dec 2026, after a crash):
 *
 * - [NOT_ENABLED]: the service is off in Settings. The owner turns
 *   it on.
 * - [ENABLED_NOT_CONNECTED]: Settings shows the switch ON, but the
 *   system has not bound the service — the classic state after the
 *   app crashed or was force-stopped: Android keeps the switch and
 *   does not rebind on its own. The app retries the off/on toggle
 *   itself (AccessibilityRebinder); the owner's manual toggle in
 *   Settings is the fallback.
 * - [CONNECTED]: the live service instance exists; screen ops work.
 *
 * Detection is operational: [CONNECTED] comes from the live instance
 * ([EnlaceAccessibilityService.instance]), never from the setting —
 * the setting only distinguishes the two disconnected states.
 */
object AccessibilityStatus {

    enum class State { CONNECTED, ENABLED_NOT_CONNECTED, NOT_ENABLED }

    const val SERVICE_CLASS = "com.marodriguezd.enlace.accessibility.EnlaceAccessibilityService"
    const val SERVICE_PACKAGE = "com.marodriguezd.enlace"

    /**
     * The state's name on the wire (presence frame, piece A of the
     * status warnings): stable snake_case the agent side reads
     * from presence.json without opening the phone's screen.
     */
    fun wireName(state: State): String = when (state) {
        State.CONNECTED -> "connected"
        State.ENABLED_NOT_CONNECTED -> "enabled_not_connected"
        State.NOT_ENABLED -> "not_enabled"
    }

    /** Pure evaluation, unit-tested on the JVM. */
    fun evaluate(
        connected: Boolean,
        enabledServices: String?,
        accessibilityEnabled: Boolean,
    ): State {
        if (connected) return State.CONNECTED
        if (accessibilityEnabled && isOurServiceListed(enabledServices)) {
            return State.ENABLED_NOT_CONNECTED
        }
        return State.NOT_ENABLED
    }

    /**
     * Whether the colon-separated `ENABLED_ACCESSIBILITY_SERVICES`
     * value lists our component. Entries are flattened component
     * names (`pkg/class`), the class absolute or relative to the
     * package (`pkg/.Class`).
     */
    fun isOurServiceListed(enabledServices: String?): Boolean {
        if (enabledServices.isNullOrBlank()) return false
        return enabledServices.split(':').any { isOwnComponent(it) }
    }

    /**
     * Whether ONE flattened list entry is our component (absolute
     * or package-relative class form). The single matcher: the
     * state evaluation and the rebinder's list surgery both use
     * it, so they can never drift apart (fresh critic, PR #36).
     */
    fun isOwnComponent(entry: String): Boolean {
        val slash = entry.indexOf('/')
        if (slash <= 0) return false
        val pkg = entry.substring(0, slash)
        var cls = entry.substring(slash + 1)
        if (cls.startsWith(".")) cls = pkg + cls
        return pkg == SERVICE_PACKAGE && cls == SERVICE_CLASS
    }

    /** The state as the running app sees it right now. */
    fun current(context: Context): State = evaluate(
        connected = EnlaceAccessibilityService.instance != null,
        enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ),
        accessibilityEnabled = Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED,
            0,
        ) == 1,
    )

    /** Why a screen op cannot run, said with the precision the state deserves. */
    fun screenOpDetail(state: State): String = when (state) {
        State.CONNECTED -> "servicio de accesibilidad activo"
        State.ENABLED_NOT_CONNECTED ->
            "servicio de accesibilidad activado en Ajustes pero no conectado: " +
                "tras un cierre el sistema no lo revincula solo; " +
                "Enlace lo reintenta por sí mismo en unos minutos; " +
                "si persiste, desactívalo y vuelve a activarlo en Ajustes"
        State.NOT_ENABLED ->
            "servicio de accesibilidad no activo (se concede en Ajustes del sistema)"
    }
}
