package de.justin.jarvis

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.RemoteInput

/** Nur für den automatischen Test: empfängt die Antwort auf die Test-Nachricht. */
class TestReplyReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val text = RemoteInput.getResultsFromIntent(i)?.getCharSequence("reply")
        Log.i(JarvisService.TAG, "test-reply: $text")
    }
}
