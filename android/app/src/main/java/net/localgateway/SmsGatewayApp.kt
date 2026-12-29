package net.localgateway

import android.app.Application
import net.localgateway.bridge.NativeBridge

/**
 * Application entry point. The Rust core library is loaded eagerly so a
 * load failure is surfaced in the UI immediately (wrong ABI, broken build).
 * No other initialization happens here: the gateway only starts when the
 * user asks (or via boot receiver if auto-start was enabled).
 */
class SmsGatewayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Touching the object runs its init block (System.loadLibrary).
        @Suppress("UNUSED_EXPRESSION")
        NativeBridge.libraryLoaded
    }
}
