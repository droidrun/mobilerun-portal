package com.mobilerun.portal.skydive

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** The Phonon voice: downloaded once over an unmetered network and checked against a pinned digest. */
internal object PhononModel {
    private const val TAG = "PhononModel"

    // One fixed revision of litert-community/phonon-31m-en (Apache-2.0).
    private const val URL =
        "https://huggingface.co/litert-community/phonon-31m-en/resolve/ee374c33f0f6f8ed1d9f761e21cdb97df6accfe8/phonon_int8.litertlm"
    private const val SIZE = 87_205_888L
    private const val SHA256 = "b33a9a0d65acec36762db38a2bff6d899f4aab34b196bb56d89fab5665eabebe"

    // MediaPipe tells model types apart by file name, so it keeps the original one.
    private const val NAME = "phonon_int8.litertlm"
    const val VOICE = "freya"

    private val fetching = AtomicBoolean(false)
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    fun file(context: Context) = File(File(context.noBackupFilesDir, "skydive"), NAME)

    fun ready(context: Context) = file(context).length() == SIZE

    /** Fetches the model in the background, unless it is here, already coming, or the network is metered. */
    fun fetch(context: Context) {
        val app = context.applicationContext
        if (ready(app) || metered(app) || !fetching.compareAndSet(false, true)) return
        thread(name = "PhononModel", isDaemon = true) {
            try {
                download(app)
                Log.i(TAG, "Voice model ready")
            } catch (e: Exception) {
                Log.w(TAG, "Voice model download failed: ${e.message}")
            } finally {
                fetching.set(false)
            }
        }
    }

    private fun metered(context: Context) =
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false

    private fun download(context: Context) {
        val target = file(context)
        val dir = target.parentFile ?: throw IOException("No folder")
        dir.mkdirs()
        val part = File(dir, "$NAME.part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            http.newCall(Request.Builder().url(URL).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val input = response.body?.byteStream() ?: throw IOException("Empty answer")
                part.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > SIZE) throw IOException("Larger than expected")
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                    }
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            if (part.length() != SIZE || hex != SHA256) throw IOException("Checksum mismatch")
            if (!part.renameTo(target)) throw IOException("Couldn't store the model")
        } finally {
            part.delete()
        }
    }
}
