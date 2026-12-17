package com.mobilerun.portal.skydive

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.whl.quickjs.android.QuickJSLoader
import com.whl.quickjs.wrapper.JSCallFunction
import com.whl.quickjs.wrapper.QuickJSContext
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Runs the Skydive command protocol (assets/skydive/[*].mjs) in QuickJS on one thread.
 * The peer only supplies data, never source.
 */
internal class SkydiveProtocol(
    context: Context,
    private val send: (String) -> Unit,
    private val activate: () -> Unit,
    private val end: (Outcome, String) -> Unit,
    private val dispatch: (String, JSONObject, (Boolean) -> Unit) -> Unit,
    private val steered: (Boolean, String) -> Unit,
) : AutoCloseable {
    enum class Outcome { FINISHED, FAILED, ACCESS_DENIED }

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "Skydive-protocol") }
    private val main = Handler(Looper.getMainLooper())
    private val alarms = HashMap<Long, Runnable>()
    private var js: QuickJSContext? = null
    private var current = ""
    @Volatile private var closed = false

    init {
        val assets = context.applicationContext.assets
        worker.execute {
            try {
                QuickJSLoader.init()
                val engine = QuickJSContext.create()
                js = engine
                val global = engine.globalObject
                fun bind(name: String, body: (Array<out Any?>) -> Any?) =
                    global.setProperty(name, JSCallFunction { args -> body(args) })
                bind("randomUUID") { UUID.randomUUID().toString() }
                bind("takeMessage") { current }
                bind("utf8Size") { (it[0] as String).toByteArray().size }
                bind("log") { Log.i(TAG, it.getOrNull(0)?.toString().orEmpty()); null }
                bind("activate") { if (!closed) main.post(activate); null }
                bind("endCall") { args ->
                    val outcome = when {
                        args.getOrNull(1) == true -> Outcome.ACCESS_DENIED
                        args.getOrNull(0) == true -> Outcome.FAILED
                        else -> Outcome.FINISHED
                    }
                    val reason = args.getOrNull(2)?.toString().orEmpty()
                    if (!closed) main.post { end(outcome, reason) }
                    null
                }
                // Still open while closing: a live session sends session.close.
                bind("sendMessage") { send(it[0] as String); null }
                bind("steered") { args ->
                    val ok = args.getOrNull(0) == true
                    val reason = args.getOrNull(1)?.toString().orEmpty()
                    if (!closed) main.post { steered(ok, reason) }
                    null
                }
                bind("alarm") { args ->
                    val id = (args[0] as Number).toLong()
                    val task = Runnable { post("alarm", id = id) }
                    alarms[id] = task
                    main.postDelayed(task, (args[1] as Number).toLong())
                    null
                }
                bind("cancelAlarm") { args ->
                    alarms.remove((args[0] as Number).toLong())?.let { main.removeCallbacks(it) }
                    null
                }
                bind("dispatch") { args ->
                    val id = (args[0] as Number).toLong()
                    val method = args[1] as String
                    val params = JSONObject(args[2] as String)
                    main.post { if (!closed) dispatch(method, params) { post("reply", it, id) } }
                    null
                }
                // The context owns its cached global object: never release it here.
                fun asset(name: String) = assets.open("skydive/$name").bufferedReader().use { it.readText() }
                // Module imports are supplied by portal-host.mjs.
                val code = listOf("commands.mjs", "android.mjs", "session.mjs", "portal-host.mjs").joinToString("\n") { name ->
                    asset(name).lineSequence().filterNot { it.startsWith("import ") }
                        .joinToString("\n") { it.removePrefix("export ") }
                }
                engine.evaluate(POLYFILLS + "const timing = " + asset("timing.json") + ";\n" + code + "\nvoid 0;", "skydive.js")
            } catch (e: Throwable) {
                Log.e(TAG, "Protocol initialization failed", e)
                main.post { end(Outcome.FAILED, "Protocol initialization failed") }
            }
        }
    }

    fun post(type: String, value: Any? = null, id: Long = 0) {
        if (closed) return
        worker.execute {
            if (closed) return@execute
            if (type == "alarm") alarms.remove(id)
            current = JSONObject().put("type", type).put("value", value ?: JSONObject.NULL).put("id", id).toString()
            try {
                js?.evaluate("pump()", "pump.js")
            } catch (e: Throwable) {
                Log.w(TAG, "Protocol error: ${e.message}")
                main.post { end(Outcome.FAILED, "Protocol error") }
            } finally {
                current = ""
            }
        }
    }

    override fun close() = close {}

    /** Tells a live session to close on the service, then releases QuickJS and calls [done] on this worker. */
    fun close(done: () -> Unit) {
        if (closed) return
        closed = true
        worker.execute {
            current = JSONObject().put("type", "stop").put("value", JSONObject.NULL).put("id", 0).toString()
            runCatching { js?.evaluate("pump()", "pump.js") }
            current = ""
            alarms.values.forEach { main.removeCallbacks(it) }
            alarms.clear()
            runCatching { js?.destroy() }
            js = null
            done()
        }
        worker.shutdown()
    }

    private companion object {
        const val TAG = "SkydiveProtocol"
        const val POLYFILLS = """
if (!Promise.withResolvers) Promise.withResolvers = function () {
  let resolve, reject;
  const promise = new Promise((a, b) => { resolve = a; reject = b; });
  return {promise, resolve, reject};
};
"""
    }
}
