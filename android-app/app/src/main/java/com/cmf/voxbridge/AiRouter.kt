package com.cmf.voxbridge

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class VoxResult(
    val linkMode: Int, // 1 = Tailscale PC, 2 = Phone Local
    val transcript: String,
    val reply: String,
    val provider: String,
    val ttsBlocks: List<ByteArray>
)

class AiRouter(private val ctx: Context) {
    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(1800, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    private val aiClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(55, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    init {
        tts = TextToSpeech(ctx.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                ttsReady = true
            }
        }
    }

    fun shutdown() {
        tts?.shutdown()
    }

    suspend fun checkLinkMode(tailscaleUrl: String, routePref: String): Int = withContext(Dispatchers.IO) {
        if (routePref == "phone_only") return@withContext 2
        val base = tailscaleUrl.trim().trimEnd('/')
        if (base.isEmpty()) return@withContext 2
        try {
            val req = Request.Builder().url("$base/health").get().build()
            probeClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) 1 else 2
            }
        } catch (_: Exception) {
            2
        }
    }

    suspend fun processVoiceTurn(
        adpcmBlocks: List<ByteArray>,
        speak: Boolean,
        tailscaleUrl: String,
        localAiUrl: String,
        localModel: String,
        routePref: String,
        log: (String) -> Unit
    ): VoxResult = withContext(Dispatchers.IO) {
        val baseTs = tailscaleUrl.trim().trimEnd('/')

        // 1. Try Home PC over Tailscale unless forced to phone-only
        if (routePref != "phone_only" && baseTs.isNotEmpty()) {
            try {
                val arr = JSONArray()
                for (blk in adpcmBlocks) {
                    arr.put(Base64.encodeToString(blk, Base64.NO_WRAP))
                }
                val bodyJson = JSONObject().apply {
                    put("adpcm_b64", arr)
                    put("speak", speak)
                }
                val req = Request.Builder()
                    .url("$baseTs/v1/vox")
                    .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                aiClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val txt = resp.body?.string() ?: "{}"
                        val j = JSONObject(txt)
                        val transcript = j.optString("transcript", "(voice)")
                        val reply = j.optString("reply", "Done.")
                        val prov = j.optString("provider", "tailscale_pc")
                        val ttsArr = j.optJSONArray("tts_adpcm_b64") ?: JSONArray()
                        val outTts = ArrayList<ByteArray>(ttsArr.length())
                        for (i in 0 until ttsArr.length()) {
                            outTts.add(Base64.decode(ttsArr.getString(i), Base64.DEFAULT))
                        }
                        return@withContext VoxResult(1, transcript, reply, prov, outTts)
                    } else {
                        log("Tailscale HTTP ${resp.code}; falling back to Phone AI")
                    }
                }
            } catch (e: Exception) {
                log("Tailscale unreachable (${e.javaClass.simpleName}); using Phone fallback")
            }
        }

        // 2. On-Phone Local AI Fallback (Termux Ollama / PocketPal / Local OpenAI-compatible server)
        val localBase = localAiUrl.trim().trimEnd('/')
        val durationSec = (adpcmBlocks.size * 0.03f)
        val promptNote = "Voice clip (${String.format(Locale.US, "%.1fs", durationSec)}) captured offline."
        val replyText = queryLocalPhoneLlm(localBase, localModel)
            ?: "Tailscale PC ($baseTs) is offline. Start your Home PC Vox server or run a local phone LLM (Ollama/PocketPal on $localBase) for offline answers."

        val localTts = if (speak) synthesizeLocalAdpcm(replyText) else emptyList()
        VoxResult(2, promptNote, replyText, "phone_local", localTts)
    }

    private fun queryLocalPhoneLlm(baseUrl: String, model: String): String? {
        if (baseUrl.isEmpty()) return null
        return try {
            // Try Ollama /api/chat first, then OpenAI-compatible /v1/chat/completions
            val ollamaBody = JSONObject().apply {
                put("model", model.ifEmpty { "llama3.2" })
                put("stream", false)
                put("messages", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("content", "Give a short friendly wrist check-in under 35 words: Home PC Tailscale is offline, confirm Phone Local AI is active.")
                }))
            }
            val r1 = Request.Builder()
                .url("$baseUrl/api/chat")
                .post(ollamaBody.toString().toRequestBody("application/json".toMediaType()))
                .build()
            aiClient.newCall(r1).execute().use { resp ->
                if (resp.isSuccessful) {
                    val j = JSONObject(resp.body?.string() ?: "{}")
                    return j.optJSONObject("message")?.optString("content")?.trim()
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun synthesizeLocalAdpcm(text: String): List<ByteArray> {
        val engine = tts ?: return emptyList()
        if (!ttsReady) return emptyList()
        val wavFile = File(ctx.cacheDir, "vox_local_tts.wav")
        wavFile.delete()
        val ok = suspendCancellableCoroutine<Boolean> { cont ->
            val id = "vox_${System.currentTimeMillis()}"
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (cont.isActive) cont.resume(true)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (cont.isActive) cont.resume(false)
                }
            })
            val rc = engine.synthesizeToFile(text.take(280), Bundle(), wavFile, id)
            if (rc != TextToSpeech.SUCCESS && cont.isActive) {
                cont.resume(false)
            }
        }
        if (!ok || !wavFile.exists() || wavFile.length() <= 44) return emptyList()
        return try {
            val bytes = wavFile.readBytes()
            val sr = ByteBuffer.wrap(bytes, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int.coerceAtLeast(8000)
            val channels = ByteBuffer.wrap(bytes, 22, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt().coerceAtLeast(1)
            val dataStart = 44
            val totalSamples = (bytes.size - dataStart) / (2 * channels)
            val mono = ShortArray(totalSamples)
            val bb = ByteBuffer.wrap(bytes, dataStart, bytes.size - dataStart).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until totalSamples) {
                val s = bb.short.toInt()
                for (c in 1 until channels) bb.short
                mono[i] = (s * 6 / 10).coerceIn(-20000, 20000).toShort()
            }
            // Resample to 8000 Hz
            val outLen = (totalSamples * 8000L / sr).toInt().coerceAtLeast(1)
            val pcm8k = ShortArray(outLen) { idx ->
                val srcIdx = ((idx.toLong() * sr) / 8000L).toInt().coerceIn(0, totalSamples - 1)
                mono[srcIdx]
            }
            AdpcmCodec.encodeBlocks(pcm8k)
        } catch (_: Exception) {
            emptyList()
        } finally {
            wavFile.delete()
        }
    }
}
