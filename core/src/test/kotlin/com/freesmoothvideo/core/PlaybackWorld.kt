package com.freesmoothvideo.core

import java.util.Random
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sign

/** How the sound starts: nothing moves at first, then the position is too far ahead and corrects itself at 90 %. */
internal enum class Sound(val silentMs: Double, val evenMs: Double, val aheadMs: Double) {
    SPEAKER(70.0, 230.0, 20.0),
    BLUETOOTH(150.0, 500.0, 150.0),
}

/** What is not perfect on the screen's side. The shares are per refresh. */
internal class Noise(
    val refreshMs: Double = 0.1,
    val missed: Double = 0.002,
    val repeated: Double = 0.0,
    val everySecondOnly: Boolean = false,
)

/**
 * A simulated player, decoder and screen around the real clock, ledger and pacer.
 * Every call lets time pass. All times are in ms, those of the video too.
 */
internal class PlaybackWorld(
    private val video: List<Long>,
    hz: Double,
    target: Double = 0.0,
    private var speed: Double = 1.0,
    private val noise: Noise = Noise(),
    seed: Long = 1,
) {
    /** A picture that reaches the screen at the refresh number [refresh], at [atMs]. The pacer expects the next one [stepMs] later in the video. */
    inner class Shown(val refresh: Int, val atMs: Double, private val picture: Picture<FrameLedger.Frame>, val stepMs: Double) {
        val realMs = ms(picture.real.ptsUs)
        val fromMs = ms(picture.from.ptsUs)
        val toMs = picture.to?.let { ms(it.ptsUs) }
        val t get() = picture.t
        val locked get() = picture.locked
        val gliding get() = picture.gliding

        /** The place in the video that the picture between two frames shows. */
        val mediaMs = fromMs + t * ((toMs ?: fromMs) - fromMs)

        /** How far the picture is ahead of the sound, as the viewer sees it. */
        val errorMs get() = offMs(mediaMs)
        val realErrorMs get() = offMs(realMs)

        private fun offMs(media: Double) = part(atMs).let { (media - it.at(atMs)) / it.speed }
    }

    private class Part(val fromMs: Double, val positionMs: Double, val slope: Double, val speed: Double) {
        fun at(ms: Double) = positionMs + (ms - fromMs) * slope
    }

    val shown = mutableListOf<Shown>()

    /** Numbers of the refreshes nobody told us about. */
    val missed = mutableSetOf<Int>()
    var now = 0.0
        private set
    var decoderStalls = false
    val countedAsMissed get() = pacer.missed

    private var position = 0.0
    private val random = Random(seed)
    private val clock = SteadyClock()
    private val ledger = FrameLedger()
    private val pacer = Pacer<FrameLedger.Frame>(clock, 1e9 / round(hz), target)

    private var refreshMs = 1000 / hz
    private val refreshes = mutableListOf(random.nextDouble() * 16)
    private var refresh = 0
    private var skip = 0
    private var lastTarget = 0.0

    private var nextReport = 0.0
    private var lastReport = 0.0
    private val clockPhase = random.nextDouble()

    private var nextFrame = 0
    private var decoderFree = 0.0
    private val parts = mutableListOf(Part(0.0, 0.0, 0.0, speed))

    init {
        clock.announceSpeed(speed, ns(0.0))
        pass(300.0, 0.0)
    }

    fun start(sound: Sound = Sound.SPEAKER) {
        clock.start()
        nextReport = now + 0.2
        pass(sound.silentMs, 0.0)
        pass(sound.evenMs)
        correct(sound.aheadMs)
    }

    /** Nothing asks for a picture during the pause. */
    fun pause(ms: Double) {
        clock.stop(ns(now))
        // The player takes back a little that was not heard yet.
        position -= 9 * speed
        lastReport = position
        pass(ms, 0.0)
    }

    fun seek(toMs: Double, sound: Sound = Sound.SPEAKER) {
        clock.stop(ns(now))
        position = toMs
        lastReport = 0.0
        ledger.flush(newPosition = true)
        clock.jump()
        nextFrame = video.indexOfFirst { it >= toMs * 1000 }
        decoderFree = now + 40
        pass(120.0, 0.0)
        start(sound)
    }

    fun jumpAhead(ms: Double) {
        position += ms
    }

    /** The speed is heard only after [heardAfterMs]. */
    fun changeSpeed(to: Double, heardAfterMs: Double) {
        clock.announceSpeed(to, ns(now))
        pass(heardAfterMs)
        speed = to
    }

    /** Returns when the first refresh at the new rate comes. */
    fun changeScreen(hz: Double): Double {
        refreshMs = 1000 / hz
        return refreshes.last()
    }

    /** Plays on. The sound is [ppm] faster than the screen; the player corrects that every 10 s. */
    fun play(ms: Double, ppm: Double = 0.0) {
        val end = now + ms
        var last = 0.0
        while (now < end - 1e-6) {
            val length = min(10_000.0, end - now)
            val wrong = if (ppm == 0.0) 0.0 else 0.3 * gauss(2.5)
            val drift = ppm * 1e-6 * length + wrong - last
            last = wrong
            correct(-drift)
            pass(length - abs(drift) * 10)
        }
    }

    /** Takes back what the position is ahead. */
    private fun correct(aheadMs: Double) = pass(abs(aheadMs) * 10, 1 - 0.1 * sign(aheadMs))

    /** The position moves at [rate] times the speed. */
    private fun pass(ms: Double, rate: Double = 1.0) {
        val part = Part(now, position, rate * speed, speed)
        parts += part
        val end = now + ms
        while (true) {
            while (refreshes.size < refresh + 5) refreshes += refreshes.last() + refreshMs
            val refreshAt = refreshes[refresh] + 0.3
            now = min(refreshAt, nextReport)
            if (now >= end) break
            position = part.at(now)
            decode()
            if (nextReport < refreshAt) report(rate) else onRefresh(refresh++)
        }
        now = end
        position = part.at(end)
    }

    /** One picture every 3 ms, as long as the ledger takes them. */
    private fun decode() {
        while (!decoderStalls && nextFrame < video.size && decoderFree <= now) {
            val ptsUs = video[nextFrame]
            if (clock.started && lastReport > ptsUs / 1000.0 + 50 * speed && ledger.hasReady) {
                ledger.skipped(ptsUs + MEDIA_US)
            } else {
                val frame = ledger.accept(ptsUs + MEDIA_US, PictureSize(64, 36), ns(now)) ?: return
                ledger.stored(ledger.arrived(frame.stampNs)!!)
                decoderFree = max(decoderFree, now - 10) + 3
            }
            nextFrame++
        }
    }

    /** The player's position: a little wrong at some speeds, never going back, at a time cut to whole ms. */
    private fun report(rate: Double) {
        var said = position
        if (rate > 0 && (now / 10).toLong() % 4 == 3L) {
            said += (WOBBLE[if (rate == 1.0) speed else round(rate * speed * 20) / 20] ?: 0.0) * (0.5 + 0.5 * random.nextDouble())
        }
        lastReport = max(said, lastReport)
        val cut = floor(now + 0.06 + 0.1 * random.nextDouble() + clockPhase) - clockPhase
        clock.report(round(lastReport * 1000) + MEDIA_US, ns(cut + 0.5))
        val kind = random.nextDouble()
        nextReport = now + when {
            kind < 0.3 -> 1 + 8 * random.nextDouble()
            kind < 0.32 -> 10 + 15 * random.nextDouble()
            else -> 10 + random.nextDouble()
        }
    }

    private fun onRefresh(number: Int) {
        if (!clock.started || noise.everySecondOnly && number % 2 == 1) return
        if (skip > 0 || random.nextDouble() < noise.missed) {
            skip = if (skip > 0) skip - 1 else if (random.nextDouble() < 0.1) 2 else 0
            missed += number + 2
            return
        }
        if (random.nextDouble() >= noise.repeated) lastTarget = refreshes[number + 2] + noise.refreshMs * gauss(3.0)

        val targetNs = ns(lastTarget)
        val waiting = !ledger.hasShown
        if (waiting) {
            pacer.jump()
            ledger.pick(clock.mediaUsAt(targetNs), clock.started)
        }
        val picture = pacer.refresh(targetNs, if (waiting) emptyList() else ledger.choice()) ?: return
        ledger.show(picture.real, picture.from)
        // The picture is handed over for 4 ms before its refresh.
        val at = (number..number + 4).first { refreshes[it] > lastTarget - 4 }
        shown += Shown(at, refreshes[at], picture, pacer.stepUs / 1000)
    }

    private fun part(ms: Double) = parts[parts.binarySearch { if (it.fromMs <= ms) -1 else 1 }.inv() - 1]

    private fun gauss(most: Double) = random.nextGaussian().coerceIn(-most, most)

    private companion object {
        // Far from zero, as on a real phone
        const val MEDIA_US = 1_000_000_000_000L
        const val SYSTEM_NS = 300_000_000_000_000L

        /** How far the reported position is off now and then, by speed. */
        val WOBBLE = mapOf(0.75 to -7.5, 0.9 to -13.0, 1.1 to 13.0, 1.25 to 11.0, 1.5 to 7.5, 1.75 to 3.7)

        fun ns(ms: Double) = SYSTEM_NS + (ms * 1e6).toLong()
        fun ms(us: Long) = (us - MEDIA_US) / 1000.0
    }
}
