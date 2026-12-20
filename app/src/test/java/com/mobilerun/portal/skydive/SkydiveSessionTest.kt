package com.mobilerun.portal.skydive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveSessionTest {
    private val ms = 1_000_000L

    private class Timer(val at: Long, val block: () -> Unit, var cancelled: Boolean = false)

    private inner class Rig(voice: Boolean = true) : Device, Link {
        var now = 1_000 * ms
        val sent = ArrayList<JSONObject>()
        val actions = ArrayList<String>()
        val timers = ArrayList<Timer>()
        var activations = 0
        var endedWith: Pair<String?, Boolean>? = null
        var controllable = true
        val pictures = Pictures(settleNs = 0)
        private var ids = 0
        val session = SkydiveSession(voice, "sess", pictures, this, this) { "e${ids++}" }

        override val width = 1080
        override val height = 2316
        override fun canControl() = controllable
        override fun pointer(x: Float, y: Float, press: Boolean) = Unit
        override fun hidePointer() = Unit
        override fun tap(x: Float, y: Float, holdMs: Long, done: (Outcome) -> Unit) {
            actions += "tap ${x.toInt()},${y.toInt()} $holdMs"
            now += holdMs * ms
            done(Outcome.DONE)
        }
        var deferDown = false
        var pendingDown: (() -> Unit)? = null
        var down = false
        override fun touchDown(x: Float, y: Float, done: (Outcome) -> Unit) {
            down = true
            actions += "down ${x.toInt()},${y.toInt()}"
            if (deferDown) pendingDown = { done(Outcome.DONE) } else done(Outcome.DONE)
        }
        override fun touchMove(x: Float, y: Float, done: (Outcome) -> Unit) {
            actions += "move ${x.toInt()},${y.toInt()}"
            done(Outcome.DONE)
        }
        override fun touchUp(done: (Outcome) -> Unit) {
            down = false
            actions += "up"
            done(Outcome.DONE)
        }
        override fun touchCancel() {
            if (!down) return
            down = false
            actions += "cancel"
        }
        override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, done: (Outcome) -> Unit) {
            actions += "swipe ${x1.toInt()},${y1.toInt()}->${x2.toInt()},${y2.toInt()}"
            done(Outcome.DONE)
        }
        override fun type(text: String, done: (Outcome) -> Unit) {
            actions += "type $text"
            done(Outcome.DONE)
        }
        var deferKeys = false
        var pendingKey: (() -> Unit)? = null
        override fun key(chord: KeyChord, done: (Outcome) -> Unit) {
            actions += "key $chord"
            if (deferKeys) pendingKey = { done(Outcome.DONE) } else done(Outcome.DONE)
        }
        override fun stroke(points: FloatArray, color: Int, width: Float) {
            actions += "stroke ${points.size / 2}"
        }
        override fun note(text: String, x: Float, y: Float, color: Int, size: Float) {
            actions += "note $text"
        }
        override fun erase(points: FloatArray, width: Float) {
            actions += "erase"
        }
        override fun clearInk() {
            actions += "clear"
        }
        override fun banner(text: String) {
            actions += "banner $text"
        }
        var interrupts = 0
        override fun interrupted() {
            interrupts++
        }

        override fun send(message: JSONObject): Boolean {
            sent += message
            return true
        }
        override fun activated() {
            activations++
        }
        override fun ended(message: String?, accessDenied: Boolean) {
            endedWith = message to accessDenied
        }
        override fun nowNs() = now
        override fun after(ms: Long, block: () -> Unit): () -> Unit {
            val t = Timer(now + ms * this@SkydiveSessionTest.ms, block)
            timers += t
            return { t.cancelled = true }
        }
        val logs = mutableListOf<String>()
        override fun log(line: String) {
            logs += line
        }
        var frames = 0
        val replies = mutableListOf<String>()
        override fun reply(text: String) {
            replies += text
        }

        /** Each new answer: how many replies came before it, and whether it followed typing. */
        val answers = mutableListOf<Pair<Int, Boolean>>()
        override fun answering(typed: Boolean) {
            answers += replies.size to typed
        }

        override fun wantFrame() {
            frames++
        }

        fun advance(byMs: Long) {
            val until = now + byMs * ms
            while (true) {
                val next = timers.filter { !it.cancelled && it.at <= until }.minByOrNull { it.at } ?: break
                timers.remove(next)
                now = maxOf(now, next.at)
                next.block()
            }
            now = until
        }

        /** A picture captured now. */
        fun picture(stamp: Long) {
            now += ms
            pictures.add(stamp, 540, 1158, now)
        }

        fun receive(json: String) = session.onMessage(json)

        private var batch = 0
        fun ready(vararg commands: Pair<Long, String>) {
            val updates = JSONArray()
            for ((stamp, command) in commands) {
                updates.put(JSONObject()
                    .put("op", "ready")
                    .put("command_id", "c${batch}_${updates.length()}")
                    .put("input_video_capture_ntp_ms", stamp)
                    .put("command", JSONObject(command)))
            }
            receive(JSONObject().put("type", "computer.commands").put("batch_seq", batch++).put("updates", updates).toString())
        }

        /** One list of statuses per message sent. */
        fun resultMessages() = sent.filter { it.optString("type") == "computer.command.results" }.map { m ->
            val list = m.getJSONArray("results")
            (0 until list.length()).map { list.getJSONObject(it).getString("status") }
        }

        fun results() = resultMessages().flatten()

        fun start() {
            session.start(null)
            receive("""{"type":"session.created","session":{"id":"sess"}}""")
        }
    }

    private fun move(x: Int, y: Int) = """{"type":"computer.move","x":{"absolute":$x},"y":{"absolute":$y}}"""
    private val click = """{"type":"computer.click","button":"left"}"""

    @Test
    fun voiceSessionGoesLiveOnHello() {
        val rig = Rig()
        rig.start()
        assertEquals(1, rig.activations)
        assertTrue(rig.session.active)
    }

    @Test
    fun clickTapsWhereThePointerWas() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(100, 200), 10L to click)
        assertEquals(listOf("tap 201,401 45"), rig.actions)
        assertEquals(listOf("succeeded"), rig.results())
        rig.advance(SkydiveSession.RESULT_AFTER_INPUT_MS)
        assertEquals(listOf("succeeded", "succeeded"), rig.results())
        assertEquals(1, rig.frames)
    }

    @Test
    fun tapsPlannedOnOnePictureRunOneAfterAnother() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(100, 200), 10L to click)
        rig.advance(500)
        rig.picture(11)
        // More taps planned on the first picture, then one on a picture taken during the run.
        rig.ready(10L to move(300, 300), 10L to click, 10L to move(50, 50), 10L to click)
        rig.advance(500)
        rig.ready(11L to move(20, 20), 11L to click)
        rig.advance(500)
        assertEquals(listOf("tap 201,401 45", "tap 601,601 45", "tap 101,101 45", "tap 41,41 45"), rig.actions)
        assertEquals(List(8) { "succeeded" }, rig.results())
    }

    @Test
    fun aTapPlannedOnAnOlderPictureThanTheLastTapIsSkipped() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.picture(11)
        rig.ready(11L to move(100, 200), 11L to click)
        rig.advance(500)
        rig.ready(10L to move(300, 300), 10L to click)
        assertEquals(1, rig.actions.size)
        assertEquals(listOf("succeeded", "succeeded", "skipped", "skipped"), rig.results())
        rig.picture(12)
        rig.ready(12L to move(300, 300), 12L to click)
        assertEquals(2, rig.actions.size)
    }

    @Test
    fun onlyTapsFollowATapOnTheSamePicture() {
        val scroll = """{"type":"computer.scroll","dx":0,"dy":-300}"""
        val longPress = """{"type":"computer.click","button":"right"}"""
        for (other in listOf(scroll, """{"type":"computer.text","text":"hi"}""", longPress, """{"type":"computer.drag"}""")) {
            val rig = Rig()
            rig.start()
            rig.picture(10)
            rig.ready(10L to move(100, 200), 10L to click)
            rig.advance(500)
            rig.ready(10L to other)
            rig.advance(500)
            assertEquals(other, listOf("tap 201,401 45"), rig.actions)
            assertEquals(other, listOf("succeeded", "succeeded", "skipped"), rig.results())
        }
    }

    @Test
    fun aCommandLeftOutEndsTheRunOfTaps() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(100, 200), 10L to click)
        rig.advance(500)
        // The tap after the typing was planned as if the typing had happened.
        rig.ready(10L to """{"type":"computer.text","text":"hi"}""", 10L to move(300, 300), 10L to click)
        rig.advance(500)
        assertEquals(1, rig.actions.size)
        assertEquals(listOf("succeeded", "succeeded", "skipped", "skipped", "skipped"), rig.results())
    }

    @Test
    fun aNewWindowEndsTheRunOfTaps() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(100, 200), 10L to click)
        rig.advance(500)
        rig.session.windowChanged()
        rig.ready(10L to move(300, 300), 10L to click)
        rig.advance(500)
        assertEquals(1, rig.actions.count { it.startsWith("tap") })
    }

    @Test
    fun aSkippedMoveNeverTurnsTheNextClickIntoADoubleTap() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(100, 200), 10L to click)
        rig.advance(200)
        rig.ready(10L to """{"type":"computer.text","text":"hi"}""", 10L to move(300, 300), 10L to click)
        rig.advance(200)
        assertEquals(1, rig.actions.size)
        assertEquals(listOf("succeeded", "succeeded", "skipped", "skipped", "skipped"), rig.results())
    }

    @Test
    fun twoQuickClicksOnOnePictureMakeADoubleTap() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(50, 50), 10L to click, 10L to click)
        rig.advance(300)
        assertEquals(2, rig.actions.count { it.startsWith("tap") })
        assertEquals(listOf("succeeded", "succeeded", "succeeded"), rig.results())
        // A third click is a tap of its own.
        rig.ready(10L to click)
        rig.advance(300)
        assertEquals(3, rig.actions.count { it.startsWith("tap") })
        assertEquals(List(4) { "succeeded" }, rig.results())
    }

    @Test
    fun dragHoldsMovesAndReleases() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(
            10L to move(10, 10),
            10L to """{"type":"computer.drag","button":"left"}""",
            10L to move(20, 30),
        )
        rig.picture(11)
        rig.ready(11L to """{"type":"computer.sleep","ms":100}""", 11L to """{"type":"computer.release"}""")
        rig.advance(400)
        assertEquals(listOf("down 21,21", "move 41,61", "up"), rig.actions)
        assertEquals(List(5) { "succeeded" }, rig.results())
    }

    @Test
    fun interruptsReachTheDevice() {
        val rig = Rig()
        rig.start()
        val before = rig.interrupts
        rig.session.windowChanged()
        assertEquals(before + 1, rig.interrupts)
    }

    @Test
    fun pressInterruptedMidwayLetsGo() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.deferDown = true
        rig.ready(10L to move(10, 10), 10L to """{"type":"computer.drag","button":"left"}""")
        rig.session.windowChanged()
        rig.pendingDown!!()
        assertEquals("cancel", rig.actions.last())
        rig.advance(SkydiveSession.RESULTS_GAP_MS + 2)
        assertEquals(listOf("succeeded", "skipped"), rig.results())
        rig.picture(11)
        rig.ready(11L to move(20, 30))
        assertFalse(rig.actions.any { it.startsWith("move") })
    }

    @Test
    fun stopLetsGoOfAPressStillOnItsWay() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.deferDown = true
        rig.ready(10L to move(10, 10), 10L to """{"type":"computer.drag","button":"left"}""")
        rig.session.stop()
        assertEquals("cancel", rig.actions.last())
        assertFalse(rig.down)
    }

    @Test
    fun logsLeaveOutWhatWasTyped() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(10, 10), 10L to """{"type":"computer.text","text":"hunter2"}""", 10L to """{"type":"computer.press","key":"x"}""")
        rig.advance(200)
        assertFalse(rig.logs.any { "hunter2" in it })
        assertTrue(rig.logs.any { it.startsWith("computer.text text=<7>") })
        assertTrue(rig.logs.any { it.startsWith("computer.press key=<1>") })
        assertTrue(rig.logs.any { it.startsWith("computer.move x=") && "x=<" !in it })
    }

    @Test
    fun anythingButMotionWhileHoldingFailsAndLetsGo() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(10, 10), 10L to """{"type":"computer.drag","button":"left"}""", 10L to """{"type":"computer.text","text":"x"}""")
        assertEquals(listOf("down 21,21", "cancel"), rig.actions)
        assertEquals(listOf("succeeded", "succeeded", "failed"), rig.results())
    }

    @Test
    fun scrollsOncePerPicture() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to """{"type":"computer.scroll","dx":0,"dy":-300}""", 10L to """{"type":"computer.scroll","dx":0,"dy":-300}""")
        rig.advance(200)
        assertEquals(1, rig.actions.size)
        assertTrue(rig.actions[0].startsWith("swipe 540,1158->540,558"))
        assertEquals(listOf("succeeded", "skipped"), rig.results())
    }

    @Test
    fun heldModifiersJoinTheNextKey() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(
            10L to """{"type":"computer.hold","key":"leftCommand"}""",
            10L to """{"type":"computer.press","key":"a"}""",
            10L to """{"type":"computer.release","key":"cmd"}""",
            10L to """{"type":"computer.press","key":"Delete"}""",
            10L to """{"type":"computer.text","text":"hi"}""",
        )
        rig.advance(200)
        assertEquals(listOf("key KeyChord(key=a, cmd=true, ctrl=false, alt=false, shift=false)",
            "key KeyChord(key=backspace, cmd=false, ctrl=false, alt=false, shift=false)", "type hi"), rig.actions)
        assertEquals(List(5) { "succeeded" }, rig.results())
    }

    @Test
    fun doubleClickStopsWhenInterruptedBetweenTaps() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(50, 50), 10L to """{"type":"computer.double_click"}""")
        assertEquals(1, rig.actions.count { it.startsWith("tap") })
        rig.session.windowChanged()
        rig.advance(300)
        assertEquals(1, rig.actions.count { it.startsWith("tap") })
        assertEquals(listOf("succeeded", "skipped"), rig.results())
    }

    @Test
    fun doubleClickStopsOnAProtectedScreen() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(50, 50), 10L to """{"type":"computer.double_click"}""")
        rig.controllable = false
        rig.advance(300)
        assertEquals(1, rig.actions.count { it.startsWith("tap") })
        assertEquals(listOf("succeeded", "skipped"), rig.results())
    }

    @Test
    fun resultsThatComeUpTogetherGoOutAsOneMessage() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.deferKeys = true
        rig.ready(10L to """{"type":"computer.press","key":"a"}""")
        // Planned while the key is still going down, so their results come up the moment it is done.
        rig.ready(
            10L to """{"type":"computer.move","x":{"absolute":100},"y":{"absolute":100}}""",
            10L to """{"type":"computer.move","x":{"absolute":100},"y":{"absolute":100}}""",
        )
        rig.ready(10L to """{"type":"computer.move","x":{"absolute":100},"y":{"absolute":100}}""")
        assertEquals(emptyList<List<String>>(), rig.resultMessages())
        rig.pendingKey!!()
        rig.advance(200)
        assertEquals(listOf(4), rig.resultMessages().map { it.size })
    }

    @Test
    fun aResultOnItsOwnIsSentAtOnce() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to """{"type":"computer.press","key":"a"}""")
        rig.advance(200)
        rig.picture(11)
        rig.ready(11L to """{"type":"computer.press","key":"b"}""")
        rig.advance(200)
        assertEquals(listOf(listOf("succeeded"), listOf("succeeded")), rig.resultMessages())
    }

    @Test
    fun resultsStillWaitingGoOutBeforeTheSessionCloses() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(
            10L to """{"type":"computer.press","key":"a"}""",
            10L to """{"type":"computer.hangup"}""",
        )
        rig.advance(200)
        val types = rig.sent.map { it.optString("type") }
        assertEquals("session.close", types.last())
        assertEquals(listOf(listOf("succeeded", "succeeded")), rig.resultMessages())
        assertTrue(types.indexOf("computer.command.results") < types.indexOf("session.close"))
    }

    @Test
    fun aKeyInterruptedMidwayEndsTheChain() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.deferKeys = true
        rig.ready(10L to """{"type":"computer.press","key":"a"}""")
        assertTrue(rig.session.say("go back"))
        rig.advance(30)
        rig.pendingKey!!()
        rig.advance(200)
        val text = rig.sent.last { it.optString("type") == "input.text.append" }
        rig.receive(JSONObject().put("type", "input.accepted").put("delivery", "inference_transport")
            .put("client_event_id", text.getString("event_id")).put("submission_id", text.getString("submission_id")).toString())
        rig.deferKeys = false
        rig.ready(10L to """{"type":"computer.press","key":"b"}""")
        assertEquals(1, rig.actions.count { it.startsWith("key") })
        assertEquals("skipped", rig.results().last())
    }

    @Test
    fun enterAfterTypingActsOnTheSameField() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to """{"type":"computer.text","text":"mobilerun"}""", 10L to """{"type":"computer.press","key":"return"}""")
        rig.advance(200)
        assertEquals(listOf("type mobilerun", "key KeyChord(key=enter, cmd=false, ctrl=false, alt=false, shift=false)"), rig.actions)
        assertEquals(listOf("succeeded", "succeeded"), rig.results())
    }

    @Test
    fun inkBackdropAndRepeatsDoNotRedraw() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        val caption = """{"type":"computer.ink","tool":"text1","points":["40,470"],"text":"391","color":"white","size":28}"""
        rig.ready(
            10L to """{"type":"computer.ink","tool":"bg","gesture":"on","points":[]}""",
            10L to caption,
            10L to """{"type":"computer.ink","tool":"bg","gesture":"off","points":[]}""",
            10L to caption,
            10L to """{"type":"computer.ink","tool":"eraser","points":["1,1","30,30"]}""",
            10L to """{"type":"computer.ink","tool":"pen","points":["1,1","2,2","3,3"]}""",
            10L to """{"type":"computer.ink","tool":"sparkles","points":["1,1"]}""",
        )
        assertEquals(listOf("note 391", "erase", "stroke 3"), rig.actions)
        assertEquals(List(6) { "succeeded" } + "failed", rig.results())
    }

    @Test
    fun labelsAndNotesAreReadAloudOnce() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        val note = """{"type":"computer.ink","tool":"text1","points":["40,470"],"text":"391"}"""
        rig.ready(10L to """{"type":"computer.label","text":"Which one?"}""", 10L to note, 10L to note)
        rig.receive("""{"type":"computer.label.updated","label":{"text":"Opening Settings"}}""")
        assertEquals(listOf("Which one?", "391", "Opening Settings"), rig.replies)
        assertTrue(rig.answers.isEmpty())
    }

    @Test
    fun typedInstructionIsAnsweredByTheFirstOutputAfterItsReceipt() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to """{"type":"computer.label","text":"Opening Settings"}""")
        assertTrue(rig.session.say("Open Clock instead"))
        val typed = rig.sent.last()
        // Output still on its way before ChatGPT has the instruction belongs to the old request.
        rig.receive("""{"type":"computer.commands","batch_seq":1,"updates":[{"op":"begin","command_id":"b1","command_type":"computer.move"}]}""")
        rig.receive("""{"type":"input.accepted","client_event_id":"${typed.getString("event_id")}","delivery":"inference_transport"}""")
        assertTrue(rig.answers.isEmpty())
        rig.ready(10L to move(1, 1))
        rig.ready(10L to move(2, 2))
        assertEquals(listOf(1 to true), rig.answers)
    }

    @Test
    fun outputAfterAQuietSpellIsANewAnswer() {
        val rig = Rig()
        rig.start()
        rig.receive("""{"type":"computer.label.updated","label":{"text":"A long story"}}""")
        rig.advance(SkydiveSession.ANSWER_GAP_MS - 1)
        rig.receive("""{"type":"computer.label.updated","label":{"text":"Same answer"}}""")
        assertTrue(rig.answers.isEmpty())
        rig.advance(SkydiveSession.ANSWER_GAP_MS)
        rig.receive("""{"type":"computer.label.updated","label":{"text":"Done"}}""")
        assertEquals(listOf(2 to false), rig.answers)
        assertEquals(listOf("A long story", "Same answer", "Done"), rig.replies)
    }

    @Test
    fun tapsAfterAQuietSpellDontCutTheReply() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to """{"type":"computer.label","text":"Your move"}""")
        rig.advance(SkydiveSession.ANSWER_GAP_MS)
        rig.picture(20)
        rig.ready(20L to move(1, 1), 20L to click)
        assertTrue(rig.answers.isEmpty())
        // The first words after the pause still count as a new answer.
        rig.ready(20L to """{"type":"computer.label","text":"I won"}""")
        rig.advance(SkydiveSession.RESULT_AFTER_INPUT_MS)
        assertEquals(listOf("Your move", "I won"), rig.replies)
        assertEquals(listOf(1 to false), rig.answers)
    }

    @Test
    fun safetyNoticeIsNotReadAloud() {
        val rig = Rig()
        rig.start()
        rig.receive("""{"type":"computer.safety.started","check_id":"s1"}""")
        rig.receive("""{"type":"computer.label.updated","label":{"text":"Hidden while checking"}}""")
        assertTrue("banner ${SkydiveSession.SAFETY_BANNER}" in rig.actions)
        assertTrue(rig.replies.isEmpty())
    }

    @Test
    fun voiceStopEndsOnlyTheTurn() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to move(1, 1), 10L to """{"type":"computer.stop"}""", 10L to click)
        assertFalse(rig.session.closed)
        assertEquals(listOf("succeeded", "succeeded", "skipped"), rig.results())
        assertTrue(rig.actions.isEmpty())
    }

    @Test
    fun hangUpClosesTheSession() {
        val rig = Rig()
        rig.start()
        rig.ready(10L to """{"type":"computer.hangup"}""")
        assertTrue(rig.session.closed)
        assertEquals("session.close", rig.sent.last().getString("type"))
        assertEquals(null to false, rig.endedWith)
    }

    @Test
    fun typedSessionWaitsForTheReceipt() {
        val rig = Rig(voice = false)
        rig.session.start("open settings")
        rig.receive("""{"type":"session.created","session":{"id":"sess"}}""")
        val text = rig.sent.single()
        assertEquals("input.text.append", text.getString("type"))
        assertEquals(0, rig.activations)
        rig.receive(JSONObject().put("type", "input.accepted").put("delivery", "inference_transport")
            .put("client_event_id", text.getString("event_id")).put("submission_id", text.getString("submission_id")).toString())
        assertEquals(1, rig.activations)
    }

    @Test
    fun steeringSkipsCommandsUntilReceived() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        assertTrue(rig.session.say("stop and go back"))
        assertFalse(rig.session.say("again"))
        rig.ready(10L to move(1, 1))
        assertEquals(listOf("skipped"), rig.results())
    }

    @Test
    fun manyResultsTogetherGoOutInSmallMessages() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.deferKeys = true
        rig.ready(10L to """{"type":"computer.press","key":"a"}""")
        repeat(45) { rig.ready(10L to move(100, 100)) }
        // A safety check interrupts, so everything planned is skipped the moment the key is done.
        rig.receive("""{"type":"computer.safety.started","check_id":"s1"}""")
        rig.pendingKey!!()
        rig.advance(200)
        assertEquals(listOf(16, 16, 14), rig.resultMessages().map { it.size })
        assertEquals(45, rig.results().count { it == "skipped" })
    }

    @Test
    fun resultsThatFollowCloselyGoOutTogether() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        // Each arrives on its own, as when the server lets go of what it held back.
        repeat(5) { rig.ready(9L to """{"type":"computer.press","key":"a"}""") }
        assertEquals(listOf(1), rig.resultMessages().map { it.size })
        rig.advance(SkydiveSession.RESULTS_GAP_MS + 2)
        assertEquals(listOf(1, 4), rig.resultMessages().map { it.size })
    }

    @Test
    fun anErrorWhileTheSessionRunsDropsWhatWasPlannedAndKeepsTheSession() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.deferKeys = true
        rig.ready(10L to """{"type":"computer.press","key":"a"}""", 10L to """{"type":"computer.press","key":"b"}""")
        rig.receive("""{"type":"error","error":{"code":"limit_exceeded","message":"Too many commands are awaiting results."}}""")
        assertTrue("Server error limit_exceeded: Too many commands are awaiting results." in rig.logs)
        rig.pendingKey!!()
        rig.advance(200)
        assertEquals(null, rig.endedWith)
        assertEquals(1, rig.actions.count { it.startsWith("key") })
        assertEquals("skipped", rig.results().last())
        // ChatGPT looks again and goes on.
        rig.deferKeys = false
        rig.picture(11)
        rig.ready(11L to """{"type":"computer.press","key":"b"}""")
        rig.advance(200)
        assertEquals("succeeded", rig.results().last())
    }

    @Test
    fun anErrorAboutTheUsersOwnInstructionEndsTheSession() {
        val rig = Rig()
        rig.start()
        assertTrue(rig.session.say("go back"))
        val text = rig.sent.last { it.optString("type") == "input.text.append" }
        rig.receive(JSONObject().put("type", "error").put("error", JSONObject()
            .put("code", "limit_exceeded").put("message", "x").put("client_event_id", text.getString("event_id"))).toString())
        assertEquals("ChatGPT ended the session (limit_exceeded)", rig.endedWith?.first)
    }

    @Test
    fun anErrorNamingTheInstructionBesideItsDetailsEndsTheSessionToo() {
        val rig = Rig()
        rig.start()
        assertTrue(rig.session.say("go back"))
        val text = rig.sent.last { it.optString("type") == "input.text.append" }
        rig.receive(JSONObject().put("type", "error").put("client_event_id", text.getString("event_id"))
            .put("error", JSONObject().put("code", "limit_exceeded").put("message", "x")).toString())
        assertEquals("ChatGPT ended the session (limit_exceeded)", rig.endedWith?.first)
    }

    @Test
    fun keysPlannedWhileEarlierOnesGoInAreNotLeftOut() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.deferKeys = true
        rig.ready(10L to """{"type":"computer.press","key":"a"}""")
        // Taken while the first key is still going in, so it doesn't show it yet.
        rig.picture(11)
        rig.advance(5)
        rig.deferKeys = false
        rig.ready(11L to """{"type":"computer.press","key":"b"}""", 11L to """{"type":"computer.text","text":"cd"}""")
        rig.pendingKey!!()
        rig.advance(200)
        assertEquals(3, rig.actions.size)
        assertEquals("type cd", rig.actions.last())
        assertEquals(listOf("succeeded", "succeeded", "succeeded"), rig.results())
    }

    @Test
    fun aKeyLeftOutEndsTheRun() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.advance(5)
        rig.ready(10L to """{"type":"computer.press","key":"a"}""")
        rig.advance(200)
        rig.controllable = false
        rig.ready(10L to """{"type":"computer.press","key":"b"}""")
        rig.controllable = true
        // Typing "c" without the "b" before it would leave the wrong text.
        rig.ready(10L to """{"type":"computer.press","key":"c"}""")
        rig.advance(200)
        assertEquals(1, rig.actions.count { it.startsWith("key") })
        assertEquals(listOf("succeeded", "skipped", "skipped"), rig.results())
    }

    @Test
    fun aTapWhoseMoveWasLeftOutIsLeftOutTooWithoutStoppingWhatFollows() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.advance(5)
        rig.ready(10L to move(100, 200), 10L to click)
        rig.advance(200)
        val taps = rig.actions.count { it.startsWith("tap") }
        // An interruption forgets the pointer, and what was planned on the old picture still comes in after it.
        rig.receive("""{"type":"computer.safety.started","check_id":"s1"}""")
        rig.receive("""{"type":"computer.safety.finished","check_id":"s1","outcome":"allowed"}""")
        rig.ready(
            10L to move(100, 300),
            10L to click,
            10L to """{"type":"computer.double_click"}""",
            10L to """{"type":"computer.drag","button":"left"}""",
        )
        rig.advance(200)
        assertEquals(taps, rig.actions.count { it.startsWith("tap") })
        assertEquals(listOf("skipped", "skipped", "skipped", "skipped"), rig.results().takeLast(4))
        assertFalse(rig.logs.any { it.startsWith("Interrupt: failed") })
    }

    @Test
    fun aTapWithNoPointerOnACurrentPictureIsRefused() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.ready(10L to click)
        assertEquals(listOf("failed"), rig.results())
    }

    @Test
    fun entitlementErrorBeforeStartIsAccessDenied() {
        val rig = Rig(voice = false)
        rig.session.start("hi")
        rig.receive("""{"type":"error","error":{"code":"skydive_not_enabled","message":"x"}}""")
        assertEquals(true, rig.endedWith?.second)
    }

    @Test
    fun handshakeTimesOut() {
        val rig = Rig()
        rig.session.start(null)
        rig.advance(SkydiveSession.HANDSHAKE_MS + 1)
        assertTrue(rig.session.closed)
        assertEquals("ChatGPT didn't respond", rig.endedWith?.first)
    }

    @Test
    fun refusedScreensAreSkipped() {
        val rig = Rig()
        rig.start()
        rig.picture(10)
        rig.controllable = false
        rig.ready(10L to move(1, 1), 10L to click)
        assertEquals(listOf("succeeded", "skipped"), rig.results())
        assertNull(rig.actions.firstOrNull())
    }

    @Test
    fun colorsParse() {
        assertEquals(0xFFFF4D4F.toInt(), SkydiveSession.color("Red", 0))
        assertEquals(0xFF102030.toInt(), SkydiveSession.color("#102030", 0))
        assertEquals(7, SkydiveSession.color("nope", 7))
    }
}
