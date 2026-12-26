package org.infiniteworship.android.audio

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Foreground playback service stub (issue #85). The manifest declares it with
 * `foregroundServiceType="mediaPlayback"` and `exported="false"` now so later
 * tickets (#91/#92) can fill in the PCM engine, media notification, media
 * session, wake lock, and binder protocol without changing the manifest.
 */
class PlaybackService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Stub: no session to keep alive yet. Later tickets promote this to
        // startForeground(...) immediately on a start request.
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
