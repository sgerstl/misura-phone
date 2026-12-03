package com.misura.phone.nav

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.misura.phone.MisuraGraph
import com.misura.phone.setup.CredentialSettings
import com.misura.phone.store.StorageCipher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioTrack
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** NavVoice.say -> its real queue -> HTTP boundary -> AudioTrack. No provider or phone is contacted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NavVoiceTest {
    private fun CountDownLatch.reached() = assertTrue("navigation stage did not finish", await(5, TimeUnit.SECONDS))

    /** Replace only external HTTP and credential storage; queue, freshness and playback stay real. */
    private fun withVoice(intercept: Interceptor, run: (NavVoice, List<Int>, CountDownLatch) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val settings = CredentialSettings(app.getSharedPreferences("nav-test", Context.MODE_PRIVATE), StorageCipher({ key }, {}))
        settings.importVoiceKey("fixture-key")
        val field = MisuraGraph::class.java.getDeclaredField("credentials").apply { isAccessible = true }
        val previous = field.get(MisuraGraph)
        field.set(MisuraGraph, settings)
        val voice = NavVoice(app)
        val clientField = NavVoice::class.java.getDeclaredField("client").apply { isAccessible = true }
        val client = (clientField.get(voice) as OkHttpClient).newBuilder().addInterceptor(intercept).build()
        clientField.set(voice, client)
        val played = Collections.synchronizedList(mutableListOf<Int>())
        val latest = CountDownLatch(1)
        val listener = ShadowAudioTrack.OnAudioDataWrittenListener { _, data, _ ->
            played += data.first().toInt()
            if (data.first() == 2.toByte()) latest.countDown()
        }
        ShadowAudioTrack.addAudioDataListener(listener)
        try { run(voice, played, latest) }
        finally {
            voice.clear()
            ShadowAudioTrack.removeAudioDataListener(listener)
            field.set(MisuraGraph, previous)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun newerInstructionDropsOlderLineStillBeingSynthesized() {
        val preparing = CountDownLatch(1); val release = CountDownLatch(1)
        withVoice(Interceptor { chain ->
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val old = Json.parseToJsonElement(body).jsonObject["input"]!!.jsonPrimitive.content == "Old turn"
            if (old) { preparing.countDown(); release.reached() }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(byteArrayOf(if (old) 1 else 2, 0).toResponseBody("audio/pcm".toMediaType())).build()
        }) { voice, played, latest ->
            voice.say("Old turn"); preparing.reached()
            voice.say("New turn"); release.countDown(); latest.reached()
            assertEquals(listOf(2), played.toList())
        }
    }

    @Test fun aTransientSpeechFailureRetriesBeforeChangingVoice() {
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        withVoice(Interceptor { chain ->
            val status = if (attempts.incrementAndGet() == 1) 503 else 200
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(byteArrayOf(2, 0).toResponseBody("audio/pcm".toMediaType())).build()
        }) { voice, played, latest ->
            voice.say("New turn"); latest.reached()
            assertEquals(2, attempts.get())
            assertEquals(listOf(2), played.toList())
        }
    }

    @Test fun aHungSpeechServiceFallsBackWithinEightSeconds() {
        com.misura.phone.brain.TinyHttp { null }.use { http ->
            http.binary = byteArrayOf(2, 0)
            withVoice(Interceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(http.base + "/speech").build())
            }) { voice, played, latest ->
                val began = System.nanoTime()
                voice.say("New turn")
                val until = began + TimeUnit.MILLISECONDS.toNanos(8_500)
                var spoken: String? = null
                while (System.nanoTime() < until && spoken == null) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    org.robolectric.shadows.ShadowTextToSpeech.getLastTextToSpeechInstance()?.let { tts ->
                        org.robolectric.Shadows.shadowOf(tts).onInitListener.onInit(android.speech.tts.TextToSpeech.SUCCESS)
                        spoken = org.robolectric.Shadows.shadowOf(tts).lastSpokenText
                    }
                    Thread.sleep(10)
                }
                assertEquals("New turn", spoken)
                assertEquals(emptyList<Int>(), played.toList())
                assertTrue("fallback exceeded line deadline", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 8_600)
            }
        }
    }

    @Test fun newerInstructionCancelsBlockedSocketWithinOneHundredMilliseconds() = blockedSocket { it.say("New turn") }
    @Test fun dropWaitingCancelsBlockedSocketWithinOneHundredMilliseconds() = blockedSocket { it.dropWaiting(); it.say("New turn") }
    @Test fun clearCancelsBlockedSocketWithinOneHundredMilliseconds() = blockedSocket { it.clear(); it.say("New turn") }

    private fun blockedSocket(replace: (NavVoice) -> Unit) {
        val first = CountDownLatch(1); val second = CountDownLatch(1)
        com.misura.phone.brain.TinyHttp { req ->
            val old = Json.parseToJsonElement(req.body).jsonObject["input"]!!.jsonPrimitive.content == "Old turn"
            if (old) { first.countDown(); null } else { second.countDown(); 200 to "" }
        }.use { http ->
            http.binary = byteArrayOf(2, 0)
            withVoice(Interceptor { chain -> chain.proceed(chain.request().newBuilder().url(http.base + "/speech").build()) }) { voice, played, latest ->
                voice.say("Old turn"); first.reached()
                val began = System.nanoTime()
                replace(voice)
                assertTrue("new navigation request stayed behind cancelled synthesis", second.await(100, TimeUnit.MILLISECONDS))
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 150)
                latest.reached()
                assertEquals(listOf(2), played.toList())
            }
        }
    }

    @Test fun conversationEndingCannotReplaceAQueuedNavigationLine() {
        val preparing = CountDownLatch(1); val release = CountDownLatch(1)
        withVoice(Interceptor { chain ->
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val old = Json.parseToJsonElement(body).jsonObject["input"]!!.jsonPrimitive.content == "Old turn"
            if (old) { preparing.countDown(); release.reached() }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(byteArrayOf(if (old) 1 else 2, 0).toResponseBody("audio/pcm".toMediaType())).build()
        }) { voice, played, latest ->
            voice.say("Old turn"); preparing.reached()
            voice.say("New turn")
            voice.say("Conversation ended", headphonesOnly = true)
            release.countDown()
            latest.reached()
            assertEquals(listOf(2), played.toList())
        }
    }

    @Test fun stoppingDuringAFailedRequestPreventsRetryAndOldPlayback() {
        val preparing = CountDownLatch(1); val release = CountDownLatch(1)
        val oldAttempts = java.util.concurrent.atomic.AtomicInteger()
        withVoice(Interceptor { chain ->
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val old = Json.parseToJsonElement(body).jsonObject["input"]!!.jsonPrimitive.content == "Old turn"
            if (old) { oldAttempts.incrementAndGet(); preparing.countDown(); release.reached() }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (old) 503 else 200).message("fixture")
                .body(byteArrayOf(2, 0).toResponseBody("audio/pcm".toMediaType())).build()
        }) { voice, played, latest ->
            voice.say("Old turn"); preparing.reached()
            voice.clear(); voice.say("New turn"); release.countDown(); latest.reached()
            assertEquals(1, oldAttempts.get())
            assertEquals(listOf(2), played.toList())
        }
    }
}
