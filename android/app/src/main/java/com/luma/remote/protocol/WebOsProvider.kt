package com.luma.remote.protocol

import com.luma.remote.R
import com.luma.remote.data.Vault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.*
import org.json.JSONObject
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** webOS second-screen service. Each connection owns its callbacks and outstanding requests. */
internal class WebOsProvider(
    private val secrets:TvSecrets,
    private val securePort:Int = 3001,
    private val legacyPort:Int = 3000,
    private val hostAllowed:(String)->Boolean = LocalAddress::valid,
    private val approvalTimeout:Long = 90000
):RemoteProvider {
    constructor(vault:Vault):this(VaultSecrets(vault))

    override val state = MutableStateFlow(RemoteState())
    private val lock = Any()
    private var current:Session? = null
    private lateinit var tv:TvDevice
    private var preferPin = true
    private fun key(prefix:String) = "$prefix:${tv.id}"

    override suspend fun connect(device:TvDevice) {
        require(device.platform == Platform.LG && hostAllowed(device.host))
        synchronized(lock) {
            disconnect()
            tv = device
            state.value = RemoteState(Phase.CONNECTING,"Connecting to LG",messageRes=R.string.status_connecting_over_local_wi_fi)
            val session = Session()
            current = session
            session.start()
        }
    }

    private inner class Session:WebSocketListener() {
        private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
        private val pending = mutableMapOf<String,CompletableDeferred<JSONObject>>()
        private var nextId = 0
        private var main:WebSocket? = null
        private var pointer:WebSocket? = null
        private var pointerReady = false
        private var registered = false
        private var paused = false
        private var timer:Job? = null
        private var legacy = false
        private var savedKey:String? = null
        private var pinned = false
        private lateinit var trust:TvTrust
        private lateinit var client:OkHttpClient
        private val port get() = if (legacy) legacyPort else securePort
        private val credential get() = key(if (legacy) "lg" else "lg-tls")

        fun start() {
            scope.launch {
                try {
                    synchronized(lock) {
                        if (current !== this@Session) return@launch
                        legacy = secrets.read(key("lg-mode")) == "legacy"
                        val fingerprint = secrets.read(key("lg-pin"))
                        pinned = fingerprint != null
                        trust = TvTrust(fingerprint)
                        savedKey = secrets.read(credential)
                        val builder = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                            .followRedirects(false).followSslRedirects(false)
                            .connectTimeout(5,TimeUnit.SECONDS).pingInterval(15,TimeUnit.SECONDS)
                        if (!legacy) builder.sslSocketFactory(trust.socketFactory(),trust).hostnameVerifier(trust.verifier(tv.host))
                        client = builder.build()
                        val scheme = if (legacy) "ws" else "wss"
                        val request = Request.Builder().url("$scheme://${tv.host}:$port/").build()
                        main = client.newWebSocket(request,this@Session)
                        timer = scope.launch {
                            delay(approvalTimeout)
                            synchronized(lock) {
                                if (current === this@Session && !registered) fail(R.string.lg_timeout)
                            }
                        }
                    }
                } catch (_:Exception) {
                    synchronized(lock) { if (current === this@Session) fail(R.string.lg_unavailable) }
                }
            }
        }

        fun close() {
            current = null
            scope.cancel()
            main?.cancel()
            pointer?.cancel()
            pending.values.forEach { it.completeExceptionally(IllegalStateException("Disconnected")) }
            pending.clear()
        }

        private fun fail(res:Int, retry:Boolean=false, reset:Boolean=false, offerLegacy:Boolean=false) {
            close()
            state.value = RemoteState(Phase.ERROR,"LG disconnected",messageRes=res,retryable=retry,lgPin=preferPin && res==R.string.lg_denied,
                legacyConnection=legacy,canResetPairing=reset,legacyAvailable=offerLegacy)
        }

        private fun pairing(pin:Boolean) {
            state.value = RemoteState(Phase.PAIRING,"LG pairing",lgPin=pin,legacyConnection=legacy,
                messageRes=if(pin) R.string.lg_enter_pin else R.string.status_accept_opentv_remote_on_your_tv)
        }

        override fun onOpen(webSocket:WebSocket,response:Response) {
            synchronized(lock) {
                if (current !== this) return
                pairing(preferPin)
                if (!webSocket.send(WebOsProtocol.register(preferPin,savedKey))) fail(R.string.lg_unavailable)
            }
        }

        fun submitPin(code:String) {
            require(WebOsProtocol.digits.matches(code))
            check(!registered && state.value.lgPin && state.value.phase == Phase.PAIRING)
            check(main?.send(WebOsProtocol.request("pin","pairing/setPin",JSONObject().put("pin",code))) == true)
            state.value = RemoteState(Phase.CONNECTING,"Checking PIN",messageRes=R.string.ui_pairing,legacyConnection=legacy)
        }

        override fun onMessage(webSocket:WebSocket,text:String) {
            synchronized(lock) {
                if (current !== this) return
                try {
                    require(text.length <= 2097152)
                    val msg = JSONObject(text)
                    val id = msg.optString("id")
                    val data = msg.optJSONObject("payload") ?: JSONObject()
                    val denied = msg.optString("type") == "error" || !data.optBoolean("returnValue",true)
                    when {
                        !registered && denied -> fail(R.string.lg_denied,reset=savedKey != null)
                        !registered && msg.optString("type") == "registered" -> {
                            val fresh = (data.opt("client-key") as? String) ?: savedKey
                            require(!fresh.isNullOrBlank() && fresh.length <= 2048)
                            if (fresh != savedKey) secrets.write(credential,fresh)
                            registered = true
                            timer?.cancel()
                            state.value = RemoteState(Phase.CONNECTING,"Loading controls",messageRes=R.string.lg_loading)
                            scope.launch { probe() }
                        }
                        !registered && id == "register" -> when (data.optString("pairingType").uppercase()) {
                            "PIN","COMBINED" -> pairing(true)
                            "PROMPT" -> pairing(false)
                        }
                        registered && denied -> pending.remove(id)?.completeExceptionally(IllegalStateException("LG declined command"))
                        registered && msg.optString("type") == "response" -> pending.remove(id)?.complete(data)
                    }
                } catch (_:Exception) {
                    fail(R.string.status_the_tv_sent_an_invalid_response_reconnect_to_try_again)
                }
            }
        }

        override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?) {
            synchronized(lock) {
                if (current !== this) return
                when {
                    trust.changed -> fail(R.string.lg_changed,reset=true)
                    !legacy && trust.observed != null && !pinned -> {
                        close()
                        state.value = RemoteState(Phase.CONNECTING,"Confirm TV",identity=PeerIdentity(trust.observed!!),
                            messageRes=R.string.status_confirm_this_tv_connection_on_your_trusted_home_network)
                    }
                    else -> fail(R.string.lg_unavailable,retry=registered,offerLegacy=!legacy && trust.observed == null)
                }
            }
        }

        override fun onClosing(webSocket:WebSocket,code:Int,reason:String) {
            webSocket.close(code,null)
            synchronized(lock) {
                if (current === this) fail(R.string.status_tv_disconnected_reconnect_to_continue,retry=registered)
            }
        }

        suspend fun request(path:String, data:JSONObject=JSONObject()):JSONObject {
            val result = CompletableDeferred<JSONObject>()
            val id = synchronized(lock) {
                check(current === this && registered)
                val id = (++nextId).toString()
                check(main?.send(WebOsProtocol.request(id,path,data)) == true)
                pending[id] = result
                id
            }
            try {
                // A slow TV must not cancel the view model's shared command consumer.
                return withTimeoutOrNull(5000) { result.await() } ?: error("No response from LG")
            } finally { synchronized(lock) { pending.remove(id) } }
        }

        private suspend fun read(path:String):JSONObject? = try {
            request(path)
        } catch (e:CancellationException) { throw e } catch (_:Exception) { null }

        private suspend fun openPointer() {
            val path = read("com.webos.service.networkinput/getPointerInputSocket")?.optString("socketPath") ?: return
            val url = WebOsProtocol.pointerUrl(path,tv.host,!legacy,port) ?: return
            val opened = CompletableDeferred<Boolean>()
            val listener = object:WebSocketListener() {
                override fun onOpen(webSocket:WebSocket,response:Response) {
                    synchronized(lock) {
                        if (current !== this@Session || pointer !== webSocket) return
                        pointerReady = true
                        opened.complete(true)
                    }
                }
                private fun lost(ws:WebSocket) {
                    synchronized(lock) {
                        if (current !== this@Session || pointer !== ws) return
                        pointerReady = false
                        pointer = null
                        opened.complete(false)
                        val old = state.value
                        if (old.phase == Phase.READY) {
                            state.value = old.copy(message="Pointer disconnected",
                                messageRes=R.string.status_pointer_disconnected_reconnect_to_restore_navigation,
                                capabilities=old.capabilities.copy(pointer=false,scroll=false,
                                    commands=old.capabilities.commands-WebOsProtocol.pointerKeys.keys))
                        }
                    }
                }
                override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?) = lost(webSocket)
                override fun onClosing(webSocket:WebSocket,code:Int,reason:String) {
                    webSocket.close(code,null)
                    lost(webSocket)
                }
            }
            synchronized(lock) {
                if (current !== this) return
                pointer = client.newWebSocket(Request.Builder().url(url).build(),listener)
            }
            if (withTimeoutOrNull(5000) { opened.await() } != true) {
                synchronized(lock) { pointer?.cancel(); pointer=null; pointerReady=false }
            }
        }

        private suspend fun probe() = coroutineScope {
            val audio = async { read("audio/getVolume") != null }
            val services = async { read("api/getServiceList")?.optJSONArray("services")?.toString().orEmpty() }
            val apps = async { WebOsProtocol.targets(read("com.webos.applicationManager/listLaunchPoints")?.optJSONArray("launchPoints")) }
            val inputs = async { WebOsProtocol.targets(read("tv/getExternalInputList")?.optJSONArray("devices"),true) }
            val mouse = launch { openPointer() }
            val commands = mutableSetOf(Command.INPUT,Command.TV,Command.CHANNEL_UP,Command.CHANNEL_DOWN,Command.POWER)
            if (audio.await()) commands += listOf(Command.VOLUME_UP,Command.VOLUME_DOWN,Command.MUTE)
            val available = services.await()
            if (available.isEmpty() || "media.controls" in available)
                commands += listOf(Command.PLAY_PAUSE,Command.REWIND,Command.FORWARD)
            val launchPoints = apps.await()
            val sources = inputs.await()
            mouse.join()
            synchronized(lock) {
                if (current !== this@Session) return@coroutineScope
                if (pointerReady) commands += WebOsProtocol.pointerKeys.keys
                val caps = Capabilities(commands,text=available.isEmpty() || "ime" in available,
                    pointer=pointerReady,scroll=pointerReady,apps=true)
                state.value = RemoteState(Phase.READY,if(pointerReady) "Connected" else "Pointer unavailable",caps,
                    messageRes=when {
                        !pointerReady -> R.string.status_pointer_disconnected_reconnect_to_restore_navigation
                        legacy -> R.string.status_connected_legacy_wi_fi_unencrypted
                        else -> R.string.status_connected_local_wi_fi
                    },legacyConnection=legacy,lgApps=launchPoints,lgInputs=sources)
            }
        }

        fun point(event:String) {
            synchronized(lock) {
                check(current === this && pointerReady && pointer?.send("type:$event\n\n") == true)
            }
        }

        suspend fun launchId(id:String) {
            request("system.launcher/launch",JSONObject().put("id",id))
        }

        suspend fun command(key:Command) {
            check(key in state.value.capabilities.commands)
            WebOsProtocol.pointerKeys[key]?.let { point("button\nname:$it"); return }
            when (key) {
                Command.VOLUME_UP -> request("audio/volumeUp")
                Command.VOLUME_DOWN -> request("audio/volumeDown")
                Command.MUTE -> {
                    val muted = read("audio/getVolume")?.let(WebOsProtocol::muted)
                        ?: read("audio/getStatus")?.let(WebOsProtocol::muted)
                        ?: WebOsProtocol.muted(request("audio/getMute")) ?: error("No mute status")
                    request("audio/setMute",JSONObject().put("mute",!muted))
                }
                Command.CHANNEL_UP -> request("tv/channelUp")
                Command.CHANNEL_DOWN -> request("tv/channelDown")
                Command.TV -> launchId("com.webos.app.livetv")
                Command.INPUT -> launchId("com.webos.app.inputpicker")
                Command.POWER -> request("system/turnOff")
                Command.PLAY_PAUSE -> {
                    request(if (paused) "media.controls/play" else "media.controls/pause")
                    paused = !paused
                }
                Command.REWIND -> request("media.controls/rewind")
                Command.FORWARD -> request("media.controls/fastForward")
                else -> error("Command unavailable")
            }
        }
    }

    private fun session() = synchronized(lock) { checkNotNull(current) }

    override suspend fun pair(code:String) = synchronized(lock) { session().submitPin(code) }
    override suspend fun command(command:Command) = session().command(command)
    override suspend fun text(value:String) {
        require(value.length in 1..1000 && state.value.capabilities.text)
        session().request("com.webos.service.ime/insertText",JSONObject().put("text",value).put("replace",false))
    }
    override suspend fun move(dx:Float,dy:Float) =
        session().point("move\ndx:${dx.toInt()}\ndy:${dy.toInt()}\ndown:0")
    override suspend fun click() = session().point("click")
    override suspend fun scroll(amount:Float) =
        session().point("scroll\ndx:0\ndy:${-amount.toInt()}")

    override suspend fun launchApp(shortcut:AppShortcut) {
        val id = WebOsProtocol.shortcutId(shortcut,state.value.lgApps)
        if (id != null) session().launchId(id) else {
            require(shortcut.kind == ShortcutKind.HTTPS)
            session().request("system.launcher/open",JSONObject().put("target",shortcut.url))
        }
    }

    suspend fun select(target:WebOsTarget, input:Boolean) {
        if (input) {
            require(target in state.value.lgInputs)
            session().request("tv/switchInput",JSONObject().put("inputId",target.id))
        } else {
            require(target in state.value.lgApps)
            session().launchId(target.id)
        }
    }

    suspend fun changePairing(pin:Boolean) {
        preferPin = pin
        connect(tv)
    }

    override fun trustIdentity(fingerprint:String) = synchronized(lock) {
        require(fingerprint == state.value.identity?.fingerprint)
        secrets.write(key("lg-pin"),fingerprint)
    }

    override fun resetPairing() = synchronized(lock) {
        check(state.value.canResetPairing)
        listOf("lg-pin","lg-tls","lg","lg-mode").forEach { secrets.remove(key(it)) }
    }

    override fun useLegacyConnection() = synchronized(lock) {
        check(state.value.legacyAvailable)
        secrets.write(key("lg-mode"),"legacy")
    }

    override fun useSecureConnection() = synchronized(lock) { secrets.remove(key("lg-mode")) }

    override fun disconnect() = synchronized(lock) {
        current?.close()
        state.value = RemoteState()
    }
}
