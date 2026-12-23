package com.livecaption.app

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Stands in for Gemini Live: the server's side of one connection. */
internal class FakeGemini : WebSocketListener() {
    val received = LinkedBlockingQueue<JSONObject>()
    @Volatile var socket: WebSocket? = null
    val opened = LinkedBlockingQueue<Unit>()
    val closed = LinkedBlockingQueue<Int>()

    override fun onOpen(webSocket: WebSocket, response: Response) {
        socket = webSocket
        opened.add(Unit)
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        received.add(JSONObject(text))
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        closed.add(code)
        webSocket.close(1000, null)
    }

    fun next(): JSONObject = received.poll(5, TimeUnit.SECONDS) ?: error("No message from the app")

    /** Gemini sends JSON in binary frames. */
    fun send(json: String) {
        socket!!.send(json.encodeUtf8())
    }

    fun ready() = send("""{"setupComplete":{}}""")

    /** Somebody said [text] in this [language]. */
    fun hears(text: String, language: String) =
        send("""{"serverContent":{"inputTranscription":{"text":"$text","languageCode":"$language"}}}""")

    /** The next piece of the translation. */
    fun says(text: String) = send("""{"serverContent":{"outputTranscription":{"text":"$text"}}}""")
}
