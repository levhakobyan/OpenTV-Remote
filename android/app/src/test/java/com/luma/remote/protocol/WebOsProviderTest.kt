package com.luma.remote.protocol

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WebOsProviderTest {
    private val tv = TvDevice("lg-test","LG test","127.0.0.1",Platform.LG)
    private val seen = LinkedBlockingQueue<JSONObject>()
    private val pointer = LinkedBlockingQueue<String>()
    private val store = TvTestStore()

    private fun simulate(server:MockWebServer,secure:Boolean = true,withPointer:Boolean = true) {
        val url = (if(secure)"wss" else "ws")+"://127.0.0.1:"+server.port+"/resources/test/netinput.pointer.sock"
        server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener() {
            override fun onMessage(webSocket:WebSocket,text:String) {
                val msg = JSONObject(text)
                seen.offer(msg)
                val id = msg.getString("id")
                val payload = msg.getJSONObject("payload")
                val answer = JSONObject().put("id",id).put("type","response")
                val data = JSONObject().put("returnValue",true)
                fun registered() {
                    answer.put("type","registered").put("id","register")
                    data.put("client-key","test-session")
                }
                when {
                    id=="register" && payload.has("client-key") -> registered()
                    id=="register" -> data.put("pairingType",payload.getString("pairingType"))
                    id=="pin" && payload.optString("pin")=="00123456" -> registered()
                    id=="pin" -> answer.put("type","error")
                    else -> when(msg.getString("uri")) {
                        "ssap://audio/getVolume" -> data.put("volume",20).put("muted",true)
                        "ssap://api/getServiceList" -> answer.put("type","error")
                        "ssap://com.webos.service.networkinput/getPointerInputSocket" -> data.put("socketPath",url)
                        "ssap://com.webos.applicationManager/listLaunchPoints" ->
                            data.append("launchPoints",JSONObject().put("id","youtube.leanback").put("title","YouTube"))
                        "ssap://tv/getExternalInputList" -> data.append("devices",JSONObject().put("id","HDMI_2").put("label","Console"))
                    }
                }
                webSocket.send(answer.put("payload",data).toString())
            }
        }))
        if (withPointer) server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener() {
            override fun onMessage(webSocket:WebSocket,text:String) { pointer.offer(text) }
        }))
    }

    private fun provider(server:MockWebServer,timeout:Long=6000L) =
        WebOsProvider(store,server.port,server.port,{it==tv.host},timeout)
    private suspend fun WebOsProvider.await(phase:Phase) = withTimeout(7000) { state.first { it.phase==phase } }
    private fun next() = checkNotNull(seen.poll(3,TimeUnit.SECONDS))
    private fun secure(server:MockWebServer):String {
        val tls = tls()
        server.useHttps(tls.factory,false)
        server.start()
        return TvTrust.fingerprint(tls.cert)
    }

    @Test fun securePinAndRemoteControlsThenReconnect() = runBlocking {
        MockWebServer().use { server ->
            val fingerprint = secure(server)
            val p = provider(server)
            try {
                p.connect(tv)
                val identity = withTimeout(5000) { p.state.first { it.identity!=null } }.identity!!
                assertEquals(fingerprint,identity.fingerprint)
                assertEquals(0,server.requestCount)
                p.trustIdentity(fingerprint)
                simulate(server)
                p.connect(tv)
                assertTrue(p.await(Phase.PAIRING).lgPin)
                val registration = next().getJSONObject("payload")
                assertEquals("PIN",registration.getString("pairingType"))
                assertFalse(registration.has("client-key"))
                assertTrue(registration.getJSONObject("manifest").getJSONArray("permissions").toString().contains("CONTROL_INPUT_TV"))
                p.pair("00123456")
                val pin = next()
                assertEquals("ssap://pairing/setPin",pin.getString("uri"))
                assertEquals("00123456",pin.getJSONObject("payload").getString("pin"))
                val state = p.await(Phase.READY)
                assertEquals("test-session",store.read("lg-tls:lg-test"))
                assertTrue(state.capabilities.pointer && state.capabilities.scroll)
                assertTrue(state.capabilities.commands.containsAll(AndroidTvProtocol.digits))
                assertEquals("Console",state.lgInputs.single().title)
                assertEquals("YouTube",state.lgApps.single().title)
                seen.clear()
                p.command(Command.OK)
                p.move(4f,-5f)
                p.click()
                p.scroll(1f)
                assertEquals("type:button\nname:ENTER\n\n",pointer.poll(2,TimeUnit.SECONDS))
                assertEquals("type:move\ndx:4\ndy:-5\ndown:0\n\n",pointer.poll(2,TimeUnit.SECONDS))
                assertEquals("type:click\n\n",pointer.poll(2,TimeUnit.SECONDS))
                assertEquals("type:scroll\ndx:0\ndy:-1\n\n",pointer.poll(2,TimeUnit.SECONDS))
                p.command(Command.MUTE)
                assertEquals("ssap://audio/getVolume",next().getString("uri"))
                assertFalse(next().getJSONObject("payload").getBoolean("mute"))
                p.select(state.lgInputs.single(),true)
                val input = next()
                assertEquals("ssap://tv/switchInput",input.getString("uri"))
                assertEquals("HDMI_2",input.getJSONObject("payload").getString("inputId"))
                p.launchApp(AppShortcut.defaults.first())
                assertEquals("youtube.leanback",next().getJSONObject("payload").getString("id"))
                p.command(Command.CHANNEL_UP)
                assertEquals("ssap://tv/channelUp",next().getString("uri"))
                p.disconnect()
                simulate(server)
                p.connect(tv)
                p.await(Phase.READY)
                assertEquals("test-session",next().getJSONObject("payload").getString("client-key"))
            } finally { p.disconnect() }
        }
    }

    @Test fun changedCertificateBlocksRegistrationAndDowngrade() = runBlocking {
        MockWebServer().use { server ->
            secure(server)
            store.write("lg-pin:lg-test","different")
            store.write("lg-tls:lg-test","saved")
            val p = provider(server)
            try {
                p.connect(tv)
                val state = p.await(Phase.ERROR)
                assertTrue(state.canResetPairing)
                assertFalse(state.legacyAvailable)
                assertEquals(0,server.requestCount)
                p.resetPairing()
                assertTrue(store.data.isEmpty())
            } finally { p.disconnect() }
        }
    }

    @Test fun explicitLegacySessionDoesNotSendSecureKeyAndRejectedPinNeverEnablesControls() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            store.write("lg-tls:lg-test","secure")
            store.write("lg-mode:lg-test","legacy")
            simulate(server,false)
            val p = provider(server)
            try {
                p.connect(tv)
                assertTrue(p.await(Phase.PAIRING).legacyConnection)
                assertFalse(next().getJSONObject("payload").has("client-key"))
                assertTrue(runCatching { p.pair("not digits") }.isFailure)
                p.pair("1234")
                assertTrue(p.await(Phase.ERROR).capabilities.commands.isEmpty())
                assertNull(store.read("lg:lg-test"))
                assertEquals("secure",store.read("lg-tls:lg-test"))
            } finally { p.disconnect() }
        }
    }

    @Test fun rejectedPinRegistrationAllowsPromptOnlyTvsToPair() = runBlocking {
        MockWebServer().use { server ->
            val fingerprint = secure(server)
            store.write("lg-pin:lg-test",fingerprint)
            server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener() {
                override fun onMessage(webSocket:WebSocket,text:String) {
                    webSocket.send("""{"type":"error","id":"register","error":"unsupported pairing type"}""")
                }
            }))
            simulate(server,withPointer=false)
            val p = provider(server)
            try {
                p.connect(tv)
                val denied = p.await(Phase.ERROR)
                assertTrue(denied.lgPin)
                assertFalse(denied.canResetPairing || denied.legacyAvailable)
                p.changePairing(false)
                assertFalse(p.await(Phase.PAIRING).lgPin)
                assertEquals("PROMPT",next().getJSONObject("payload").getString("pairingType"))
                assertEquals(fingerprint,store.read("lg-pin:lg-test"))
            } finally { p.disconnect() }
        }
    }

    @Test fun promptModeTimesOutWithoutApproval() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            store.write("lg-mode:lg-test","legacy")
            val p = provider(server,800)
            try {
                simulate(server,false,withPointer=false)
                simulate(server,false,withPointer=false)
                p.connect(tv)
                p.await(Phase.PAIRING)
                next()
                p.changePairing(false)
                assertFalse(p.await(Phase.PAIRING).lgPin)
                assertEquals("PROMPT",next().getJSONObject("payload").getString("pairingType"))
                assertFalse(p.await(Phase.ERROR).retryable)
                assertNull(store.read("lg:lg-test"))
            } finally { p.disconnect() }
        }
    }

    @Test fun wakePacketIsLimitedToOneHardwareAddress() {
        assertNull(WebOsWake.address("FF:FF:FF:FF:FF:FF"))
        assertNull(WebOsWake.address("invalid"))
        val packet = WebOsWake.packet("02-11-22-33-44-aa")
        assertEquals(102,packet.size)
        assertTrue(packet.take(6).all { it == (-1).toByte() })
        assertTrue(packet.drop(6).chunked(6).all { it == listOf<Byte>(2,17,34,51,68,-86) })
    }

    @Test fun rejectsOffTvPointerAndPlaintextDowngrade() {
        val root = "192.168.1.25"
        for (u in listOf("ws://$root:3000/p","wss://$root:8001/p","wss://u@$root:3001/p","wss://192.168.1.26:3001/p")) {
            assertNull(WebOsProtocol.pointerUrl(u,root,true,3001))
        }
        assertEquals(true,WebOsProtocol.muted(JSONObject("""{"volumeStatus":{"muteStatus":true}}""")))
        assertNull(WebOsProtocol.muted(JSONObject()))
    }
}
