package com.luma.remote.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

data class WebOsTarget(val id:String, val title:String)

internal object WebOsProtocol {
    private val targetId = Regex("[a-zA-Z0-9_.-]{1,192}")
    val digits = Regex("[0-9]{4,8}")
    val pointerKeys = mapOf(
        Command.UP to "UP", Command.DOWN to "DOWN", Command.LEFT to "LEFT", Command.RIGHT to "RIGHT",
        Command.OK to "ENTER", Command.BACK to "BACK", Command.HOME to "HOME",
        Command.SETTINGS to "MENU", Command.GUIDE to "GUIDE", Command.INFO to "INFO"
    ) + AndroidTvProtocol.digits.mapIndexed { i, key -> key to i.toString() }

    private val permissions = listOf(
        "LAUNCH", "READ_INSTALLED_APPS", "READ_INPUT_DEVICE_LIST", "CONTROL_INPUT_TV",
        "CONTROL_AUDIO", "CONTROL_POWER", "CONTROL_INPUT_MEDIA_PLAYBACK",
        "CONTROL_MOUSE_AND_KEYBOARD", "CONTROL_INPUT_TEXT", "CONTROL_INPUT_JOYSTICK"
    )

    fun register(pin:Boolean, key:String?):String {
        val manifest = JSONObject().put("manifestVersion",1).put("permissions",JSONArray(permissions))
        val payload = JSONObject().put("manifest",manifest).put("forcePairing",false)
            .put("pairingType",if(pin) "PIN" else "PROMPT")
        if (key != null) payload.put("client-key",key)
        return JSONObject().put("type","register").put("id","register").put("payload",payload).toString()
    }

    fun request(id:String, path:String, data:JSONObject = JSONObject()) =
        JSONObject().put("type","request").put("id",id).put("uri","ssap://$path").put("payload",data).toString()

    // Only open the resource on the same TV, with the same transport and certificate.
    fun pointerUrl(path:String, host:String, secure:Boolean, port:Int):String? = runCatching {
        val u = URI(path)
        require(u.scheme == (if (secure) "wss" else "ws") && u.host == host && u.port == port)
        require(u.userInfo == null && u.fragment == null && u.rawPath.startsWith("/"))
        path
    }.getOrNull()

    fun targets(items:JSONArray?, inputs:Boolean = false):List<WebOsTarget> = buildList {
        if (items == null) return@buildList
        for (i in 0 until minOf(512,items.length())) {
            val item = items.optJSONObject(i) ?: continue
            if (!inputs && !item.optBoolean("visible",true)) continue
            val id = item.optString("id")
            if (!id.matches(targetId)) continue
            val name = item.optString(if(inputs) "label" else "title")
                .filterNot(Char::isISOControl).trim().take(80).ifBlank { id }
            add(WebOsTarget(id,name))
        }
    }.distinctBy { it.id }.sortedBy { it.title.lowercase() }

    fun shortcutId(shortcut:AppShortcut, apps:List<WebOsTarget>):String? {
        require(shortcut.isValid())
        val catalog = ShortcutCatalog.apps.firstOrNull { it.url == shortcut.url }
        val id = when (catalog?.name) {
            "YouTube" -> "youtube.leanback"
            "Netflix" -> "netflix"
            "Prime Video" -> "amazon"
            "Spotify" -> "spotify-beehive"
            "Disney+" -> "com.disney.disneyplus-prod"
            "Twitch" -> "tv.twitch"
            "Plex" -> "cdp-30"
            else -> if (shortcut.kind == ShortcutKind.PACKAGE) shortcut.url else null
        }
        return apps.firstOrNull { it.id == id || (catalog != null && it.title.equals(catalog.name,true)) }?.id ?: id
    }

    fun muted(p:JSONObject):Boolean? {
        val status = p.optJSONObject("volumeStatus") ?: p
        for (key in listOf("mute","muted","muteStatus")) {
            if (status.has(key) && !status.isNull(key)) return status.getBoolean(key)
        }
        return null
    }
}
