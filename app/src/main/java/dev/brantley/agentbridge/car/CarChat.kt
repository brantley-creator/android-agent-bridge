package dev.brantley.agentbridge.car

import android.content.Context
import dev.brantley.agentbridge.R
import dev.brantley.agentbridge.net.BridgeLog
import java.util.UUID

/**
 * Owns car chat state: per-bot history, the outgoing queue, and the live socket.
 * Car messages only carry text. They never call PhoneCore or the RPC handler.
 */
class CarChat(
    val notifier: CarPoster,
    private val standingText: (String) -> String,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(
        CarNotifier(context),
        { bot -> context.getString(R.string.car_standing, bot) },
    )

    val history = CarHistory()
    private val pending = ArrayDeque<PendingSay>()
    private val lock = Any()
    private val driveLock = Any()
    private val prompted = HashSet<String>()
    private var sender: ((String) -> Boolean)? = null
    private var inCar = false
    private var postsAllowed = true

    @Volatile
    var bots: List<String> = listOf(CarBots.DEFAULT)

    /** The driver said something to [bot]. Shows it in the conversation and sends it. */
    fun say(bot: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            showCurrent(bot, alert = false)
            return
        }
        val sentAt = clock()
        history.add(bot, CarLine(fromMe = true, text = clean, at = sentAt))
        showCurrent(bot, alert = false)
        val frame = CarFrames.say(UUID.randomUUID().toString(), bot, clean, sentAt)
        val sent = synchronized(lock) { sender?.invoke(frame) == true }
        if (!sent) {
            synchronized(lock) {
                pending.addLast(PendingSay(frame, sentAt, bot))
                while (pending.size > 20) pending.removeFirst()
            }
            BridgeLog.d(TAG, "car.say queued until the car socket connects")
        }
    }

    /** Shows the conversation for [bot] so the driver can tap Reply in the car. */
    fun prompt(bot: String) {
        showCurrent(bot, alert = false)
    }

    fun markRead(bot: String) {
        history.markRead(bot)
        showCurrent(bot, alert = false)
    }

    fun onCarConnection(type: Int) {
        val show = ArrayList<String>()
        val cancel = ArrayList<String>()
        synchronized(driveLock) {
            if (!postsAllowed) return
            if (isConnectedCar(type)) {
                if (inCar) return
                inCar = true
                bots.forEach { bot ->
                    if (history.unread(bot) == 0 && prompted.add(bot.lowercase())) show.add(bot)
                }
            } else if (inCar || prompted.isNotEmpty()) {
                inCar = false
                prompted.clear()
                bots.filter { history.unread(it) == 0 }.forEach { cancel.add(it) }
            }
        }
        show.forEach { showCurrent(it, alert = false) }
        cancel.forEach { notifier.cancel(it) }
    }

    fun allowPosts() {
        synchronized(driveLock) { postsAllowed = true }
    }

    fun clearDrive() {
        synchronized(driveLock) {
            inCar = false
            prompted.clear()
        }
    }

    fun onServiceStopped() {
        synchronized(driveLock) {
            postsAllowed = false
            inCar = false
            prompted.clear()
        }
        notifier.cancelAll(bots)
    }

    fun onSettingsDisabled(configured: List<String>) {
        synchronized(driveLock) {
            postsAllowed = false
            inCar = false
            prompted.clear()
        }
        notifier.cancelAll(configured)
    }

    fun attach(send: (String) -> Boolean) {
        synchronized(lock) { sender = send }
    }

    fun detach() {
        synchronized(lock) { sender = null }
    }

    fun onConnected() {
        val dropped: List<PendingSay>
        synchronized(lock) {
            val current = sender ?: return
            current(CarFrames.sync())
            val now = clock()
            val fresh = ArrayList<PendingSay>()
            val expired = ArrayList<PendingSay>()
            for (item in pending) {
                if (now - item.sentAt > CAR_PENDING_MAX_AGE_MS) expired.add(item) else fresh.add(item)
            }
            pending.clear()
            val failed = fresh.filterNot { current(it.frame) }
            failed.forEach { pending.addLast(it) }
            dropped = expired
        }
        for (item in dropped) {
            history.add(item.bot, CarLine(fromMe = false, text = STALE_PENDING_NOTE, at = clock()))
            showCurrent(item.bot, alert = true)
        }
    }

    fun onFrame(raw: String) {
        when (val frame = CarFrames.parse(raw)) {
            is CarInbound.Reply -> {
                val bot = CarBots.match(bots, frame.bot) ?: frame.bot
                history.add(bot, CarLine(fromMe = false, text = frame.text, at = clock()))
                showCurrent(bot, alert = true)
            }
            is CarInbound.Status -> when (frame.webhook) {
                "failed" -> {
                    BridgeLog.e(TAG, "car webhook failed status=${frame.status}")
                    val bot = bots.first()
                    history.add(bot, CarLine(false, "I couldn't reach your agent. The message is saved on the relay.", clock()))
                    showCurrent(bot, alert = true)
                }
                "stale" -> {
                    BridgeLog.d(TAG, "car webhook stale")
                    val bot = bots.first()
                    history.add(bot, CarLine(false, STALE_DELIVERY_NOTE, clock()))
                    showCurrent(bot, alert = true)
                }
            }
            is CarInbound.Error -> BridgeLog.e(TAG, "car frame rejected: ${frame.error}")
            is CarInbound.Ack, null -> Unit
        }
    }

    private fun showCurrent(bot: String, alert: Boolean) {
        val standing: String?
        val lines: List<CarLine>
        val unread: Int
        synchronized(driveLock) {
            if (!postsAllowed) return
            lines = history.lines(bot)
            unread = history.unread(bot)
            standing = if (inCar && unread == 0) standingText(bot) else null
        }
        notifier.show(bot, lines, unread, alert, standing)
    }

    private data class PendingSay(val frame: String, val sentAt: Long, val bot: String)

    companion object {
        private const val TAG = "CarChat"
        const val CAR_PENDING_MAX_AGE_MS = 5 * 60_000L
        const val STALE_PENDING_NOTE = "Not sent: this message was more than 5 minutes old."
        const val STALE_DELIVERY_NOTE = "Not delivered: this message was too old to send."
    }
}
