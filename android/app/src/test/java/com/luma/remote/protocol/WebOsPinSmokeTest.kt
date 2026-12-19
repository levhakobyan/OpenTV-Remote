package com.luma.remote.protocol

import okhttp3.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.Proxy
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Opt in with an independently checked local TV address and certificate. No PIN is entered or saved. */
class WebOsPinSmokeTest {
    @Test fun tvAcceptsPinRequest() {
        val host = System.getenv("WEBOS_TEST_HOST").orEmpty()
        val fingerprint = System.getenv("WEBOS_TEST_FINGERPRINT").orEmpty()
        assumeTrue(LocalAddress.valid(host) && fingerprint.matches(Regex("[0-9a-f]{64}")))
        val trust = TvTrust(fingerprint)
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
            .sslSocketFactory(trust.socketFactory(),trust).hostnameVerifier(trust.verifier(host)).build()
        val events = LinkedBlockingQueue<String>()
        val connection = client.newWebSocket(Request.Builder().url("wss://$host:3001/").build(),object:WebSocketListener() {
            override fun onOpen(webSocket:WebSocket,response:Response) {
                webSocket.send(WebOsProtocol.register(true,null))
            }
            override fun onMessage(webSocket:WebSocket,text:String) {
                val msg = JSONObject(text)
                if (msg.optString("type") == "response") {
                    events.offer(msg.getJSONObject("payload").optString("pairingType"))
                } else if (msg.optString("type") == "error") events.offer("TV rejected registration")
            }
            override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?) {
                events.offer(t.javaClass.simpleName)
            }
        })
        try {
            assertEquals("PIN",events.poll(8,TimeUnit.SECONDS))
        } finally {
            connection.close(1000,null)
            client.dispatcher.executorService.shutdown()
        }
    }
}
