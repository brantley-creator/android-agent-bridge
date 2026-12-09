package dev.brantley.agentbridge

import dev.brantley.agentbridge.car.CarChat
import dev.brantley.agentbridge.car.CarLine
import dev.brantley.agentbridge.car.CarPoster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarChatTest {
    @Test
    fun pendingSayOlderThanFiveMinutesIsNotResent() {
        var now = 1_700_000_000_000L
        val chat = CarChat(SilentPoster(), { "Talk to $it." }, { now })
        val sent = mutableListOf<String>()
        chat.attach { frame ->
            sent += frame
            false
        }
        chat.say("Travel Bot", "find a hotel")
        assertEquals(1, sent.size)
        assertTrue(sent.single().contains("\"sentAt\":$now"))
        sent.clear()
        now += 6 * 60_000L
        chat.attach { frame ->
            sent += frame
            true
        }
        chat.onConnected()
        assertEquals(listOf("""{"type":"car.sync"}"""), sent)
        assertEquals(
            listOf("find a hotel", CarChat.STALE_PENDING_NOTE),
            chat.history.lines("Travel Bot").map { it.text },
        )
    }

    @Test
    fun pendingSayOneMinuteOldIsResentUnchanged() {
        var now = 1_700_000_000_000L
        val chat = CarChat(SilentPoster(), { "Talk to $it." }, { now })
        val sent = mutableListOf<String>()
        var accept = false
        chat.attach { frame ->
            sent += frame
            accept
        }
        chat.say("Sauron Bot", "turn on the lights")
        val spoken = now
        val original = sent.single()
        assertTrue(original.contains("\"sentAt\":$spoken"))
        assertEquals(spoken, chat.history.lines("Sauron Bot").single { it.fromMe }.at)
        sent.clear()
        now += 60_000L
        accept = true
        chat.onConnected()
        assertEquals(listOf("""{"type":"car.sync"}""", original), sent)
        assertFalse(chat.history.lines("Sauron Bot").any { it.text == CarChat.STALE_PENDING_NOTE })
    }

    @Test
    fun staleWebhookStatusTellsTheDriver() {
        val chat = CarChat(SilentPoster(), { "Talk to $it." }, { 40L })
        chat.bots = listOf("Travel Bot")
        chat.onFrame("""{"type":"car.status","id":"m1","webhook":"stale","status":0}""")
        assertEquals(listOf(CarChat.STALE_DELIVERY_NOTE), chat.history.lines("Travel Bot").map { it.text })
    }
}

private class SilentPoster : CarPoster {
    override fun show(bot: String, lines: List<CarLine>, unread: Int, alert: Boolean, standing: String?) = Unit

    override fun cancel(bot: String) = Unit

    override fun cancelAll(bots: List<String>) = Unit
}
