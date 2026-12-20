package com.mobilerun.portal.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal enum class Outcome { DONE, REFUSED, INVALID }

/** What the session needs from the phone. Callbacks may arrive on any thread the caller marshals back. */
internal interface Device {
    val width: Int
    val height: Int
    fun canControl(): Boolean
    fun pointer(x: Float, y: Float, press: Boolean)
    fun hidePointer()
    fun tap(x: Float, y: Float, holdMs: Long, done: (Outcome) -> Unit)
    fun touchDown(x: Float, y: Float, done: (Outcome) -> Unit)
    fun touchMove(x: Float, y: Float, done: (Outcome) -> Unit)
    fun touchUp(done: (Outcome) -> Unit)
    fun touchCancel()
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, done: (Outcome) -> Unit)
    fun type(text: String, done: (Outcome) -> Unit)
    fun key(chord: KeyChord, done: (Outcome) -> Unit)
    fun stroke(points: FloatArray, color: Int, width: Float)
    fun note(text: String, x: Float, y: Float, color: Int, size: Float)
    fun erase(points: FloatArray, width: Float)
    fun clearInk()
    fun banner(text: String)

    /** The session moved on: input queued for the old turn must not reach the screen. */
    fun interrupted()
}

internal interface Link {
    fun send(message: JSONObject): Boolean
    fun activated()
    fun ended(message: String?, accessDenied: Boolean)
    fun nowNs(): Long
    fun after(ms: Long, block: () -> Unit): () -> Unit

    /** Ask for a new picture of the screen as soon as possible. */
    fun wantFrame()

    /** Words ChatGPT shows the user (a label or a written note), for reading aloud. */
    fun reply(text: String)

    /**
     * ChatGPT started a new answer: its first output after a typed instruction ([typed]), or its first
     * words after a quiet spell, which in voice mode is how an answer to something the user said begins.
     */
    fun answering(typed: Boolean)
    fun log(line: String)
}

/**
 * One Skydive conversation over the data channel: receipts, command updates and their results.
 * Ready commands run one at a time in arrival order; each gets exactly one result. Single-threaded.
 */
internal class SkydiveSession(
    private val voice: Boolean,
    private val sessionId: String,
    private val pictures: Pictures,
    private val device: Device,
    private val link: Link,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    enum class Status(val wire: String, val code: String?) {
        SUCCEEDED("succeeded", null),
        SKIPPED("skipped", "stale_context"),
        FAILED("failed", "invalid_command"),
    }

    private class Ready(val id: String, val stamp: Long?, val command: JSONObject, val epoch: Int)
    private class Preview(val type: String, val epoch: Int)
    private class Pending(val eventId: String, val submissionId: String, val cancel: () -> Unit)
    private class Held(val anchor: Pictures.Picture, var x: Float, var y: Float, val cancel: () -> Unit)
    private class Tap(val stamp: Long, val x: Float, val y: Float, val endNs: Long, var paired: Boolean = false)
    private class Note(val text: String, val x: Float, val y: Float, val atNs: Long)

    var active = false
        private set
    var closed = false
        private set
    private var created = false
    private var initialText: String? = null
    private var pending: Pending? = null
    private var lastBatch: Long? = null
    private val previews = HashMap<String, Preview>()
    private val finished = HashSet<String>()
    private val queue = ArrayDeque<Ready>()
    private var running = false
    private var epoch = 0
    private var safetyCheck: String? = null
    private var pointerX = Float.NaN
    private var pointerY = Float.NaN
    private var held: Held? = null
    private val outbox = ArrayList<JSONObject>()
    private var lastResultsNs: Long? = null
    private var laterFlush: (() -> Unit)? = null
    private var batching = 0
    private val modifiers = LinkedHashSet<String>()
    private var modifierBudget: (() -> Unit)? = null
    private var chainStamp: Long? = null
    private var lastTap: Tap? = null
    private var movedSinceTap = false
    private val scrolled = HashSet<Long>()
    private var sleeping: Pair<() -> Unit, (Status) -> Unit>? = null
    private val notes = ArrayList<Note>()
    private var awaitingAnswer = false
    private var lastOutputNs: Long? = null
    private var afterQuiet = false
    private var handshake: (() -> Unit)? = null

    private val hasPointer get() = !pointerX.isNaN()

    /** Starts the handshake. A typed session sends [text] once the server says hello. */
    fun start(text: String?) {
        initialText = text?.trim()?.takeIf { it.isNotEmpty() }
        handshake = link.after(HANDSHAKE_MS) { end("ChatGPT didn't respond", false) }
    }

    fun onMessage(text: String) {
        if (closed) return
        if (text.length > 65_536) return end("ChatGPT sent an oversized message", false)
        val m = runCatching { JSONObject(text) }.getOrNull() ?: return link.log("Unreadable message")
        when (val type = m.optString("type")) {
            "session.created" -> onCreated(m)
            "input.accepted" -> onReceipt(m)
            "computer.commands" -> onCommands(m)
            "computer.label.updated" -> onLabel(m)
            "computer.safety.started" -> {
                safetyCheck = m.optString("check_id")
                interrupt("safety check")
                device.banner(SAFETY_BANNER)
            }
            "computer.safety.finished" -> {
                safetyCheck = null
                val outcome = m.optString("outcome")
                if (outcome != "allowed") end(if (outcome == "blocked") "ChatGPT stopped for safety" else "ChatGPT's safety check didn't pass", false)
            }
            "tool.call" -> link.send(JSONObject()
                .put("type", "tool.result.submit")
                .put("call_id", m.optString("call_id"))
                .put("status", "failed")
                .put("output", "No such tool on this device.")
                .put("event_id", newId()))
            "error" -> onError(m)
            "closed", "session.closed" -> {
                link.log("Server closed: ${m.optString("reason")}")
                finish(null, false, sendClose = false)
            }
            "telemetry.frame" -> Unit
            else -> link.log("Ignored event $type")
        }
    }

    /** A typed instruction: the first one, or steering while the session runs. */
    fun say(text: String): Boolean {
        val t = text.trim()
        if (closed || !created || pending != null || t.isEmpty() || t.length > 8192) return false
        val eventId = newId()
        val submissionId = newId()
        if (!link.send(JSONObject()
                .put("type", "input.text.append")
                .put("source", "typed")
                .put("text", t)
                .put("event_id", eventId)
                .put("submission_id", submissionId))
        ) return false
        pending = Pending(eventId, submissionId, link.after(HANDSHAKE_MS) { end("ChatGPT didn't receive the message", false) })
        awaitingAnswer = true
        if (active) interrupt("new instruction")
        return true
    }

    val awaitingReceipt get() = pending != null

    /** The window under control changed, or the screen rotated: earlier pictures show something else. */
    fun windowChanged() {
        if (closed) return
        pictures.newGeneration()
        notes.clear()
        device.clearInk()
        interrupt("window changed")
    }

    fun stop() = finish(null, false, sendClose = true)

    fun end(message: String?, accessDenied: Boolean) = finish(message, accessDenied, sendClose = true)

    private fun finish(message: String?, accessDenied: Boolean, sendClose: Boolean) {
        if (closed) return
        interrupt("session end")
        flush(all = true)
        laterFlush?.invoke()
        laterFlush = null
        closed = true
        handshake?.invoke()
        pending?.cancel?.invoke()
        if (sendClose && (active || pending != null)) link.send(JSONObject().put("type", "session.close").put("event_id", newId()))
        pending = null
        link.ended(message, accessDenied)
    }

    private fun onCreated(m: JSONObject) {
        val id = m.optJSONObject("session")?.optString("id")
        if (id != sessionId) link.log("Session id differs from the answer")
        created = true
        val text = initialText
        if (voice || text == null) activate() else if (!say(text)) end("Couldn't send the task", false)
    }

    private fun activate() {
        if (active) return
        active = true
        handshake?.invoke()
        handshake = null
        link.activated()
    }

    private fun onReceipt(m: JSONObject) {
        val p = pending ?: return
        if (m.optString("client_event_id") != p.eventId) return
        val sub = m.opt("submission_id")
        if (sub != null && sub != JSONObject.NULL && sub != p.submissionId) return
        p.cancel()
        pending = null
        activate()
    }

    /** Output from ChatGPT. Spoken requests aren't announced, so a new answer shows only as words after quiet. */
    private fun output() {
        val now = link.nowNs()
        val last = lastOutputNs
        lastOutputNs = now
        if (last != null && now - last >= ANSWER_GAP_MS * 1_000_000) afterQuiet = true
        if (awaitingAnswer && pending == null) {
            awaitingAnswer = false
            afterQuiet = false
            link.answering(true)
        }
    }

    /** Taps after a pause are the same task going on; words after one may answer something the user said. */
    private fun reply(text: String) {
        if (afterQuiet) {
            afterQuiet = false
            link.answering(false)
        }
        link.reply(text)
    }

    private fun onLabel(m: JSONObject) {
        output()
        if (safetyCheck != null || pending != null) return
        val label = m.opt("label")
        val text = (m.optJSONObject("label")?.optString("text") ?: (label as? String) ?: m.optString("text")).trim()
        if (text.isEmpty() || text.length > 8192) return
        device.banner(text)
        reply(text)
    }

    private fun onError(m: JSONObject) {
        val error = m.optJSONObject("error")
        val code = (error?.optString("code") ?: m.optString("code")).orEmpty()
        val message = (error?.optString("message") ?: m.optString("message")).orEmpty()
        // Its own words say what it objected to.
        link.log("Server error $code: ${message.take(200)}")
        // Once a session runs, an error turns down one message or drops what ChatGPT had planned, and ChatGPT
        // looks again. The server closes a session itself when it is over. A refused instruction still ends it.
        val named = (error?.optString("client_event_id") ?: m.optString("client_event_id")).orEmpty()
        if (active && pending?.eventId != named) {
            interrupt("server error")
            pump()
            return
        }
        val early = !active && pending == null
        val words = "$code $message".replace(Regex("[^A-Za-z']+"), " ")
        val denied = early && Signaling.deniesAccess(words)
        val shown = when {
            denied -> "This ChatGPT account doesn't have Skydive"
            code.matches(Regex("[a-z_]{1,40}")) -> "ChatGPT ended the session ($code)"
            else -> "ChatGPT ended the session"
        }
        end(shown, denied)
    }

    private fun onCommands(m: JSONObject) {
        val seq = m.optLong("batch_seq", -1)
        lastBatch?.let { if (seq != it + 1) link.log("Batch $seq after $it") }
        lastBatch = seq
        val updates = m.optJSONArray("updates") ?: return
        val count = min(updates.length(), 128)
        if (count > 0) output()
        // A turn's end runs after the commands before it in its batch, but nothing queued earlier.
        val ending = (0 until count).any { i ->
            updates.optJSONObject(i)?.takeIf { it.optString("op") == "ready" }?.optJSONObject("command")?.optString("type") in TERMINAL
        }
        if (ending && (running || queue.isNotEmpty())) interrupt("turn ending")
        var stopped = false
        for (i in 0 until count) {
            val u = updates.optJSONObject(i) ?: continue
            val id = u.optString("command_id")
            if (id.isEmpty() || id.length > 256) continue
            when (u.optString("op")) {
                "begin" -> if (id !in finished) previews[id] = Preview(u.optString("command_type"), epoch)
                "delta" -> Unit
                "cancelled" -> {
                    finished += id
                    val p = previews.remove(id)
                    if (p != null && breaksSequence(p.type)) interrupt("cancelled ${p.type}")
                }
                "ready" -> {
                    if (!finished.add(id)) {
                        link.log("Repeated ready $id")
                        continue
                    }
                    val p = previews.remove(id)
                    val command = u.optJSONObject("command")
                    if (command == null) {
                        result(id, Status.FAILED)
                        continue
                    }
                    val terminal = command.optString("type") in TERMINAL
                    val stamp = if (u.has("input_video_capture_ntp_ms")) u.optLong("input_video_capture_ntp_ms") else null
                    val at = when {
                        stopped || (safetyCheck != null && !terminal) -> -1
                        p != null && p.epoch < epoch -> p.epoch
                        else -> epoch
                    }
                    queue.addLast(Ready(id, stamp, command, at))
                    if (terminal) stopped = true
                }
            }
        }
        if (finished.size > 65_536) finished.clear()
        pump()
    }

    private fun breaksSequence(type: String) = when (type) {
        "", "computer.move", "computer.drag", "computer.release" -> true
        "computer.hold", "computer.press", "computer.hotkey", "computer.sleep" -> modifiers.isNotEmpty() || chainStamp != null
        else -> false
    }

    private fun terminal(id: String, type: String) {
        if (type == "computer.stop" && voice) {
            interrupt("turn ended")
            pictures.inputDone(link.nowNs())
            result(id, Status.SUCCEEDED)
            return
        }
        interrupt("hang up")
        result(id, Status.SUCCEEDED)
        finish(null, false, sendClose = true)
    }

    private fun pump(): Unit = batch {
        while (!running && !closed) {
            val r = queue.removeFirstOrNull() ?: return@batch
            val type = r.command.optString("type")
            if (type in TERMINAL && r.epoch >= 0) {
                terminal(r.id, type)
                continue
            }
            if (r.epoch < epoch || pending != null || safetyCheck != null) {
                endRuns()
                result(r.id, Status.SKIPPED)
                continue
            }
            running = true
            val runEpoch = epoch
            execute(r) { status ->
                running = false
                if (closed) return@execute
                batch {
                    result(r.id, status)
                    log(r, status)
                    if (status != Status.SUCCEEDED) {
                        lastTap = null
                        endRuns()
                    }
                    if (status == Status.FAILED && epoch == runEpoch) interrupt("failed ${r.command.optString("type")}")
                    pump()
                }
            }
        }
    }

    /** Taps and keys planned ahead run on only while none before them was left out. */
    private fun endRuns() {
        pictures.endBurst()
        chainStamp = null
    }

    private fun log(r: Ready, status: Status) {
        val c = r.command
        // Text, keys and characters can be private: log only their length.
        val detail = c.keys().asSequence().filter { it != "type" && it != "points" }.joinToString(" ") {
            val v = c.opt(it).toString()
            if (it in LOGGED_FIELDS) "$it=${v.take(40)}" else "$it=<${v.length}>"
        }
        link.log("${c.optString("type")} $detail -> ${status.wire}")
    }

    private fun result(id: String, status: Status) {
        val r = JSONObject().put("command_id", id).put("status", status.wire)
        status.code?.let { r.put("code", it) }
        outbox += r
        if (batching == 0) flush()
    }

    /** Results that come up together go out as one message. */
    private inline fun batch(block: () -> Unit) {
        batching++
        try {
            block()
        } finally {
            if (--batching == 0) flush()
        }
    }

    private fun flush(all: Boolean = false) {
        while (outbox.isNotEmpty()) {
            val last = lastResultsNs
            if (!all && last != null) {
                val wait = RESULTS_GAP_MS * 1_000_000 - (link.nowNs() - last)
                if (wait > 0) {
                    if (laterFlush == null) {
                        laterFlush = link.after(wait / 1_000_000 + 1) {
                            laterFlush = null
                            if (!closed) flush()
                        }
                    }
                    return
                }
            }
            val part = outbox.take(RESULTS_PER_MESSAGE)
            repeat(part.size) { outbox.removeAt(0) }
            if (part.size > 1) link.log("${part.size} results in one message")
            link.send(JSONObject()
                .put("type", "computer.command.results")
                .put("results", JSONArray(part))
                .put("held_modifiers", JSONArray())
                .put("event_id", newId()))
            lastResultsNs = link.nowNs()
        }
    }

    private fun interrupt(reason: String) {
        epoch++
        pictures.endBurst()
        device.interrupted()
        link.log("Interrupt: $reason")
        modifiers.clear()
        modifierBudget?.invoke()
        modifierBudget = null
        sleeping?.let { (cancel, done) ->
            sleeping = null
            cancel()
            done(Status.SKIPPED)
        }
        held?.cancel?.invoke()
        held = null
        // Also lets go of a press still on its way, before its result reached the session.
        device.touchCancel()
        chainStamp = null
        lastTap = null
        pointerX = Float.NaN
        pointerY = Float.NaN
    }

    // --- Commands --------------------------------------------------------------------------------

    private fun execute(r: Ready, done: (Status) -> Unit) {
        val c = r.command
        val type = c.optString("type")
        val picture = r.stamp?.let(pictures::find)
        val h = held
        if (h != null && type != "computer.move" && type != "computer.sleep" && type != "computer.release") {
            h.cancel()
            held = null
            device.touchCancel()
            return done(Status.FAILED)
        }
        if (modifiers.isNotEmpty() && type !in KEY_TYPES && type != "computer.sleep") return done(Status.FAILED)
        when (type) {
            "computer.move" -> move(r, picture, done)
            "computer.click" -> click(r, picture, done)
            "computer.double_click" -> doubleClick(r, picture, done)
            "computer.drag" -> press(r, picture, done)
            "computer.release" -> release(r, picture, done)
            "computer.scroll" -> scroll(r, picture, done)
            "computer.text" -> text(r, picture, done)
            "computer.press", "computer.hotkey" -> key(r, picture, done)
            "computer.hold" -> hold(r, picture, done)
            "computer.sleep", "computer.wait" -> sleep(c, done)
            "computer.label" -> {
                val text = c.optString("text").trim()
                if (text.isEmpty() || text.length > 8192) return done(Status.FAILED)
                device.banner(text)
                reply(text)
                done(Status.SUCCEEDED)
            }
            "computer.ink" -> done(ink(c, picture ?: pictures.newest()))
            "computer.annotations.clear" -> {
                notes.clear()
                device.clearInk()
                done(Status.SUCCEEDED)
            }
            else -> done(Status.FAILED)
        }
    }

    private fun fresh(p: Pictures.Picture?) = p != null && pictures.isFresh(p)

    /** Taps planned on one picture run one after another, as long as none of them is left out. */
    private fun tappable(p: Pictures.Picture?) = p != null && (pictures.isFresh(p) || pictures.inBurst(p))

    /**
     * After a real input, earlier pictures are out of date. Ask for a new one and hold the result back
     * briefly, so the next picture the server sees after the result already shows the outcome.
     */
    private fun settled(outcome: Outcome, quick: Boolean = false, tapOn: Pictures.Picture? = null, then: (Status) -> Unit) {
        if (outcome != Outcome.DONE) return then(status(outcome))
        pictures.inputDone(link.nowNs(), tapOn)
        if (quick) return then(Status.SUCCEEDED)
        link.after(FRAME_AFTER_INPUT_MS) { if (!closed) link.wantFrame() }
        link.after(RESULT_AFTER_INPUT_MS) { if (!closed) then(Status.SUCCEEDED) }
    }

    private fun toDeviceX(x: Double, p: Pictures.Picture) = ((x + 0.5) * device.width / p.width).toFloat()
    private fun toDeviceY(y: Double, p: Pictures.Picture) = ((y + 0.5) * device.height / p.height).toFloat()
    private fun toPictureX(x: Float, p: Pictures.Picture) = x.toDouble() * p.width / device.width - 0.5
    private fun toPictureY(y: Float, p: Pictures.Picture) = y.toDouble() * p.height / device.height - 0.5

    /** Picture coordinate from an axis object: exactly one of absolute or relative. */
    private fun axis(value: Any?, current: Double?): Double? {
        val o = value as? JSONObject ?: return (value as? Number)?.toDouble()
        val abs = o.opt("absolute") as? Number
        val rel = o.opt("relative") as? Number
        return when {
            abs != null && rel == null -> abs.toDouble()
            rel != null && abs == null && current != null -> current + rel.toDouble()
            else -> null
        }
    }

    private fun move(r: Ready, picture: Pictures.Picture?, done: (Status) -> Unit) {
        movedSinceTap = true
        val h = held
        val p = picture ?: h?.anchor ?: return done(Status.SKIPPED)
        if (h == null && !tappable(p)) return done(Status.SKIPPED)
        val curX = if (hasPointer) toPictureX(pointerX, p) else null
        val curY = if (hasPointer) toPictureY(pointerY, p) else null
        val x = axis(r.command.opt("x"), curX) ?: return done(Status.FAILED)
        val y = axis(r.command.opt("y"), curY) ?: return done(Status.FAILED)
        if (x < -0.5 || y < -0.5 || x >= p.width || y >= p.height) return done(Status.FAILED)
        val dx = toDeviceX(x.coerceAtLeast(0.0), p)
        val dy = toDeviceY(y.coerceAtLeast(0.0), p)
        pointerX = dx
        pointerY = dy
        device.pointer(dx, dy, false)
        if (h == null) return done(Status.SUCCEEDED)
        if (abs(h.x - dx) < 0.5f && abs(h.y - dy) < 0.5f) return done(Status.SUCCEEDED)
        h.x = dx
        h.y = dy
        device.touchMove(dx, dy) { done(status(it)) }
    }

    /** Clicks normally use the pointer; coordinates on the click itself are taken as a move first. */
    private fun aimFromCommand(c: JSONObject, p: Pictures.Picture?): Boolean {
        if (!c.has("x") && !c.has("y")) return true
        p ?: return false
        val x = axis(c.opt("x"), null) ?: return false
        val y = axis(c.opt("y"), null) ?: return false
        if (x < 0 || y < 0 || x >= p.width || y >= p.height) return false
        pointerX = toDeviceX(x, p)
        pointerY = toDeviceY(y, p)
        movedSinceTap = true
        return true
    }

    private fun click(r: Ready, picture: Pictures.Picture?, done: (Status) -> Unit) {
        val button = r.command.optString("button", "left")
        if (button != "left" && button != "right") return done(Status.FAILED)
        if (!aimFromCommand(r.command, picture)) return done(Status.FAILED)
        // A long press opens something new, so it needs a current picture and nothing follows it blind.
        val usable = if (button == "left") tappable(picture) else fresh(picture)
        // With no pointer, the move before it was left out. On an out-of-date picture so is this, without stopping what follows.
        if (!hasPointer) return done(if (usable) Status.FAILED else Status.SKIPPED)
        val x = pointerX
        val y = pointerY
        val previous = lastTap
        val now = link.nowNs()
        val second = button == "left" && previous != null && !previous.paired && !movedSinceTap &&
            previous.stamp == r.stamp && previous.x == x && previous.y == y && now - previous.endNs <= DOUBLE_TAP_LIMIT_NS
        if (!second && !usable) return done(Status.SKIPPED)
        if (!device.canControl()) return done(Status.SKIPPED)
        val hold = if (button == "right") LONG_PRESS_MS else TAP_MS
        // The first of two clicks on one picture is a double tap in the making: don't hold it back.
        val pairing = !second && button == "left" &&
            queue.firstOrNull()?.let { it.command.optString("type") == "computer.click" && it.stamp == r.stamp } == true
        val runEpoch = epoch
        val go = {
            device.pointer(x, y, true)
            device.tap(x, y, hold) { outcome ->
                // An interrupt meanwhile has already reset tap and chain state: don't bring it back.
                if (outcome == Outcome.DONE && epoch == runEpoch) {
                    val end = link.nowNs()
                    chainStamp = null
                    lastTap = if (second) previous!!.also { it.paired = true } else if (button == "left") Tap(r.stamp ?: -1, x, y, end) else null
                    movedSinceTap = false
                }
                settled(outcome, quick = pairing, tapOn = picture.takeIf { button == "left" }, then = done)
            }
        }
        val wait = if (second) DOUBLE_TAP_GAP_NS - (now - previous!!.endNs) else 0
        if (wait <= 0) return go()
        link.after(wait / 1_000_000 + 1) {
            when {
                closed -> Unit
                epoch != runEpoch || !device.canControl() -> done(Status.SKIPPED)
                else -> go()
            }
        }
    }

    private fun doubleClick(r: Ready, picture: Pictures.Picture?, done: (Status) -> Unit) {
        if (!aimFromCommand(r.command, picture)) return done(Status.FAILED)
        if (!tappable(picture) || !device.canControl()) return done(Status.SKIPPED)
        if (!hasPointer) return done(Status.FAILED)
        val x = pointerX
        val y = pointerY
        device.pointer(x, y, true)
        val runEpoch = epoch
        device.tap(x, y, TAP_MS) { first ->
            if (first != Outcome.DONE) return@tap done(status(first))
            link.after(DOUBLE_TAP_GAP_NS / 1_000_000 + 20) {
                if (closed) return@after
                // The first tap may have opened a protected screen, or the turn may have moved on.
                if (epoch != runEpoch || !device.canControl()) {
                    pictures.inputDone(link.nowNs())
                    return@after done(Status.SKIPPED)
                }
                device.tap(x, y, TAP_MS) { secondTap ->
                    chainStamp = null
                    lastTap = null
                    settled(secondTap, tapOn = picture, then = done)
                }
            }
        }
    }

    private fun press(r: Ready, picture: Pictures.Picture?, done: (Status) -> Unit) {
        if (r.command.optString("button", "left") != "left" || r.command.has("x") || r.command.has("y")) return done(Status.FAILED)
        if (!fresh(picture) || !device.canControl()) return done(Status.SKIPPED)
        if (!hasPointer) return done(Status.FAILED)
        val x = pointerX
        val y = pointerY
        device.pointer(x, y, true)
        val runEpoch = epoch
        device.touchDown(x, y) { outcome ->
            // Interrupted while pressing: let go rather than leave a stale drag held.
            if (outcome == Outcome.DONE && (closed || epoch != runEpoch)) {
                device.touchCancel()
                return@touchDown done(Status.SKIPPED)
            }
            if (outcome == Outcome.DONE) {
                val cancel = link.after(HOLD_LIMIT_MS) {
                    if (held != null) {
                        device.touchCancel()
                        held = null
                        interrupt("held too long")
                    }
                }
                held = Held(picture!!, x, y, cancel)
            }
            done(status(outcome))
        }
    }

    private fun release(r: Ready, picture: Pictures.Picture?, done: (Status) -> Unit) {
        val c = r.command
        val key = c.optString("key")
        if (key.isNotEmpty()) {
            val name = modifierName(key) ?: return done(Status.FAILED)
            if (!modifiers.remove(name)) return done(Status.FAILED)
            if (modifiers.isEmpty()) {
                modifierBudget?.invoke()
                modifierBudget = null
            }
            return done(Status.SUCCEEDED)
        }
        if (c.has("character") || c.has("x") || c.has("y") || c.optString("button", "left") != "left") return done(Status.FAILED)
        val h = held
        if (h != null) {
            h.cancel()
            held = null
            return device.touchUp { outcome -> settled(outcome, then = done) }
        }
        if (modifiers.isNotEmpty()) {
            modifiers.clear()
            modifierBudget?.invoke()
            modifierBudget = null
            return done(Status.SUCCEEDED)
        }
        done(Status.SKIPPED)
    }

    private fun scroll(r: Ready, picture: Pictures.Picture?, done: (Status) -> Unit) {
        val c = r.command
        val dxRaw = c.opt("dx") as? Number ?: return done(Status.FAILED)
        val dyRaw = c.opt("dy") as? Number ?: return done(Status.FAILED)
        if (dxRaw.toDouble() == 0.0 && dyRaw.toDouble() == 0.0) return done(Status.SUCCEEDED)
        val p = picture
        if (p == null || !fresh(p) || p.stamp in scrolled) return done(Status.SKIPPED)
        if (!device.canControl()) return done(Status.SKIPPED)
        val w = device.width.toFloat()
        val h = device.height.toFloat()
        var vx = (dxRaw.toDouble() * w / p.width).toFloat()
        var vy = (dyRaw.toDouble() * h / p.height).toFloat()
        val shrink = max(abs(vx) / (w * 0.9f), abs(vy) / (h * 0.8f))
        if (shrink > 1f) {
            vx /= shrink
            vy /= shrink
        }
        var sx = if (hasPointer) pointerX else w / 2
        var sy = if (hasPointer) pointerY else h / 2
        sx = sx.coerceIn(min(w - 2, max(1f, 1f - vx)), max(1f, min(w - 2, w - 2 - vx)))
        sy = sy.coerceIn(min(h - 2, max(1f, 1f - vy)), max(1f, min(h - 2, h - 2 - vy)))
        device.swipe(sx, sy, sx + vx, sy + vy) { outcome ->
            if (outcome == Outcome.DONE) {
                scrolled += p.stamp
                chainStamp = null
            }
            settled(outcome, then = done)
        }
    }

    /** Keys and text planned while earlier ones were still going in belong to the same run. */
    private fun usableForKeys(r: Ready, picture: Pictures.Picture?): Boolean {
        if (fresh(picture)) return true
        val stamp = r.stamp ?: return false
        val chain = chainStamp ?: return false
        return picture != null && stamp >= chain
    }

    private fun text(r: Ready, picture: Pictures.Picture?, done: (Status) -> Unit) {
        val text = r.command.opt("text") as? String ?: return done(Status.FAILED)
        if (text.isEmpty() || text.length > 8192) return done(Status.FAILED)
        if (!usableForKeys(r, picture) || !device.canControl()) return done(Status.SKIPPED)
        val runEpoch = epoch
        device.type(text) { outcome ->
            // Keys right after typing (Enter, Tab) still act on the same field, unless the turn moved on.
            chainStamp = if (outcome == Outcome.DONE && epoch == runEpoch) r.stamp else null
            settled(outcome, quick = continuesChain(r), then = done)
        }
    }

    private fun continuesChain(r: Ready): Boolean {
        val next = queue.firstOrNull() ?: return false
        val stamp = r.stamp ?: return false
        val nextStamp = next.stamp ?: return false
        return nextStamp >= stamp && next.command.optString("type") in KEY_TYPES + "computer.text"
    }

    private fun hold(r: Ready, picture: Pictures.Picture?, done: (Status) -> Unit) {
        val name = modifierName(r.command.optString("key")) ?: return done(Status.FAILED)
        if (!usableForKeys(r, picture)) return done(Status.SKIPPED)
        if (!modifiers.add(name)) return done(Status.FAILED)
        if (modifierBudget == null) modifierBudget = link.after(HOLD_LIMIT_MS) {
            modifierBudget = null
            interrupt("modifier held too long")
        }
        chainStamp = r.stamp
        done(Status.SUCCEEDED)
    }

    private fun key(r: Ready, picture: Pictures.Picture?, done: (Status) -> Unit) {
        val c = r.command
        val chord = if (c.optString("type") == "computer.hotkey") {
            hotkey(c.optString("name")) ?: return done(Status.FAILED)
        } else {
            val raw = (c.opt("key") as? String) ?: (c.opt("character") as? String) ?: return done(Status.FAILED)
            val parsed = KeyChord.parse(listOf(raw)) ?: return done(Status.FAILED)
            parsed.copy(
                cmd = parsed.cmd || "cmd" in modifiers,
                ctrl = parsed.ctrl || "ctrl" in modifiers,
                alt = parsed.alt || "alt" in modifiers,
                shift = parsed.shift || "shift" in modifiers,
            )
        }
        if (!usableForKeys(r, picture) || !device.canControl()) return done(Status.SKIPPED)
        val runEpoch = epoch
        device.key(chord) { outcome ->
            val endsChain = chord.primary && chord.key in setOf("c", "x", "v", "z", "y")
            chainStamp = if (outcome == Outcome.DONE && !endsChain && epoch == runEpoch) r.stamp else null
            settled(outcome, quick = continuesChain(r), then = done)
        }
    }

    private fun hotkey(name: String): KeyChord? = when (name.lowercase()) {
        "select_all" -> KeyChord("a", cmd = true)
        "copy" -> KeyChord("c", cmd = true)
        "cut" -> KeyChord("x", cmd = true)
        "paste" -> KeyChord("v", cmd = true)
        "undo" -> KeyChord("z", cmd = true)
        "redo" -> KeyChord("z", cmd = true, shift = true)
        "back", "browser_back" -> KeyChord("back")
        "home" -> KeyChord("go_home")
        "recents", "app_switcher" -> KeyChord("recents")
        "spotlight" -> KeyChord("spotlight")
        else -> null
    }

    private fun sleep(c: JSONObject, done: (Status) -> Unit) {
        val ms = (c.opt("ms") ?: c.opt("duration_ms") ?: if (c.optString("type") == "computer.wait") 1000 else null) as? Number
            ?: return done(Status.FAILED)
        val wait = ms.toLong()
        if (wait < 0 || wait >= HOLD_LIMIT_MS) return done(Status.FAILED)
        val cancel = link.after(wait) {
            val s = sleeping ?: return@after
            sleeping = null
            s.second(Status.SUCCEEDED)
        }
        sleeping = cancel to done
    }

    private fun ink(c: JSONObject, p: Pictures.Picture?): Status {
        val tool = c.optString("tool")
        val gesture = c.optString("gesture")
        when {
            tool == "bg" || tool == "selection" || tool == "paste" -> return Status.SUCCEEDED
            gesture == "on" || gesture == "off" -> return Status.SUCCEEDED
        }
        val isPen = tool == "pen" || tool.matches(Regex("pen[2-7]"))
        if (!isPen && tool != "text1" && tool != "eraser") return Status.FAILED
        p ?: return Status.SKIPPED
        val points = points(c.optJSONArray("points"), p) ?: return Status.FAILED
        val scale = device.width.toFloat() / p.width
        val size = (c.opt("size") as? Number)?.toFloat()?.takeIf { it > 0 }
        when {
            tool == "eraser" -> device.erase(points, (size ?: 24f).coerceIn(4f, 96f) * scale)
            isPen -> device.stroke(points, color(c.optString("color"), BLUE), (size ?: 4f).coerceIn(1f, 64f) * scale)
            else -> {
                val text = c.optString("text").trim()
                if (text.isEmpty() || text.length > 8192) return Status.FAILED
                val x = points[0]
                val y = points[1]
                val now = link.nowNs()
                notes.removeAll { now - it.atNs > NOTE_REPEAT_NS }
                if (notes.any { it.text == text && abs(it.x - x) < 24 && abs(it.y - y) < 24 }) return Status.SUCCEEDED
                notes += Note(text, x, y, now)
                device.note(text, x, y, color(c.optString("color"), WHITE), (size ?: 24f) * scale)
                reply(text)
            }
        }
        return Status.SUCCEEDED
    }

    /** Points as "x,y" strings (or pairs), clamped into the picture and scaled to the screen. */
    private fun points(raw: JSONArray?, p: Pictures.Picture): FloatArray? {
        if (raw == null || raw.length() == 0 || raw.length() > 4096) return null
        val out = FloatArray(raw.length() * 2)
        for (i in 0 until raw.length()) {
            val v = raw.opt(i)
            val (x, y) = when (v) {
                is String -> v.split(',').takeIf { it.size == 2 }?.let { it[0].trim().toDoubleOrNull() to it[1].trim().toDoubleOrNull() }
                is JSONArray -> (v.opt(0) as? Number)?.toDouble() to (v.opt(1) as? Number)?.toDouble()
                is JSONObject -> (v.opt("x") as? Number)?.toDouble() to (v.opt("y") as? Number)?.toDouble()
                else -> null
            } ?: return null
            if (x == null || y == null) return null
            out[2 * i] = toDeviceX(x.coerceIn(0.0, p.width - 1.0), p)
            out[2 * i + 1] = toDeviceY(y.coerceIn(0.0, p.height - 1.0), p)
        }
        return out
    }

    private fun status(o: Outcome) = when (o) {
        Outcome.DONE -> Status.SUCCEEDED
        Outcome.REFUSED -> Status.SKIPPED
        Outcome.INVALID -> Status.FAILED
    }

    companion object {
        private val LOGGED_FIELDS = setOf("x", "y", "button", "dx", "dy", "duration_ms", "ms", "gesture", "tool", "color", "size")
        const val HANDSHAKE_MS = 15_000L
        const val HOLD_LIMIT_MS = 10_000L
        /** The server turns down a message with 46 results; it has taken messages with 25. */
        const val RESULTS_PER_MESSAGE = 16
        /**
         * It also turns down messages while too many earlier ones wait for its receipt, so results that follow
         * closely go out together.
         */
        const val RESULTS_GAP_MS = 25L
        const val TAP_MS = 45L
        const val LONG_PRESS_MS = 600L
        const val DOUBLE_TAP_GAP_NS = 60_000_000L
        const val DOUBLE_TAP_LIMIT_NS = 220_000_000L
        const val NOTE_REPEAT_NS = 3_000_000_000L
        const val FRAME_AFTER_INPUT_MS = 70L
        const val RESULT_AFTER_INPUT_MS = 130L
        const val SAFETY_BANNER = "ChatGPT is double-checking this step…"
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val BLUE = 0xFF3D7BFF.toInt()
        private val TERMINAL = setOf("computer.stop", "computer.hangup")
        /** Silence from ChatGPT that separates one answer from the next. */
        const val ANSWER_GAP_MS = 2_000L
        private val KEY_TYPES = setOf("computer.press", "computer.hotkey", "computer.hold", "computer.release")

        private val named = mapOf(
            "white" to WHITE, "black" to 0xFF111111.toInt(), "red" to 0xFFFF4D4F.toInt(), "green" to 0xFF2FBF71.toInt(),
            "blue" to BLUE, "yellow" to 0xFFFFD43B.toInt(), "orange" to 0xFFFF922B.toInt(), "purple" to 0xFF9B5DE5.toInt(),
            "pink" to 0xFFF06595.toInt(), "gray" to 0xFF9AA0A6.toInt(), "grey" to 0xFF9AA0A6.toInt(),
            "cyan" to 0xFF22B8CF.toInt(), "magenta" to 0xFFE64980.toInt(),
        )

        fun color(value: String, fallback: Int): Int {
            val v = value.trim().lowercase()
            if (v.matches(Regex("#[0-9a-f]{6}"))) return (0xFF000000 or v.substring(1).toLong(16)).toInt()
            return named[v] ?: fallback
        }

        fun modifierName(raw: String): String? {
            val n = raw.lowercase().replace("_", "").removePrefix("left").removePrefix("right").removeSuffix("left").removeSuffix("right")
            return when (n) {
                "shift" -> "shift"
                "alt", "option", "opt" -> "alt"
                "ctrl", "control" -> "ctrl"
                "cmd", "command", "meta", "super" -> "cmd"
                else -> null
            }
        }
    }
}
