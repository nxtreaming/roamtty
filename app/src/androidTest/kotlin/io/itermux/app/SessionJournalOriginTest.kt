package io.itermux.app

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.itermux.app.data.Host
import io.itermux.app.data.logsInUnattended
import io.itermux.app.session.SessionJournal
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SessionJournalOriginTest {
    @Test fun firstEditPreservesLegacyOriginsAndKeepsUpdatedSecretsOnTheSameLogin() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ItermuxApp
        val name = "test-origin-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(ignored: String, mode: Int) = app.getSharedPreferences(name, mode)
        }
        val prefs = context.getSharedPreferences("session-journal", Context.MODE_PRIVATE)
        val host = Host(name = "Original", address = "fixture-a", port = 2222, username = "dev", auth = "KEY")
        val edited = host.copy(address = "fixture-b", encryptedKey = byteArrayOf(3))
        val sameLogin = host.copy(encryptedKey = byteArrayOf(4))
        val journal = SessionJournal(context)
        try {
            val old = JSONObject().put("id", "legacy").put("hostId", host.id).put("mode", "TMUX")
            prefs.edit().putString("sessions", JSONArray().put(old).toString()).commit()
            // Before an edit, old versions' cards still use their saved host, including its current credential.
            assertFalse(journal.read().single().sourceConfirmed)
            for (invalid in listOf(JSONObject.NULL, JSONObject().put("auth", "future-auth"))) {
                old.put("source", invalid).put("sourceConfirmed", true)
                prefs.edit().putString("sessions", JSONArray().put(old).toString()).commit()
                assertFalse(journal.read().single().sourceConfirmed)
            }
            assertSame(sameLogin, journal.read().single().restoreHost(sameLogin))
            journal.rememberSourceBeforeEdit(host)
            journal.rememberSourceBeforeEdit(edited)
            val entry = journal.read().single()
            assertSame(sameLogin, entry.restoreHost(sameLogin))
            assertFalse(entry.sourceConfirmed)
            val restored = entry.restoreHost(edited)
            assertEquals(host.target(), restored.target())
            assertNull(restored.encryptedKey)
            assertNull(restored.encryptedPassword)
            assertFalse(restored.logsInUnattended(app.vault))
            val stored = JSONArray(prefs.getString("sessions", "[]")).getJSONObject(0).getJSONObject("source")
            assertEquals(setOf("address", "port", "username", "auth"), stored.keys().asSequence().toSet())
        } finally { app.deleteSharedPreferences(name) }
    }
}
