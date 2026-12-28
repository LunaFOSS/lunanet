package com.lunanet.app

internal object Native {
    private val loaded by lazy { System.loadLibrary("lunanet") }
    lateinit var app: NetApplication
    private external fun execute(data: ByteArray, fd: Int): ByteArray
    fun request(op: String, input: Doc = Doc(), fd: Int = -1): Doc {
        loaded
        val output = execute(input.change("op" to op).toString().toByteArray(), fd).decodeToString()
        if (output == "null") return Doc()
        return Doc(output).also { if (it.has("error")) throw InvalidSettings(it.text("error")) }
    }

    fun validateProfile(profile: Doc) {
        request("validate", doc("settings" to doc("profile" to profile)))
    }

    // Large captures cross JNI as raw chunks to avoid two Base64 conversions per chunk.
    @JvmStatic fun captureChunk(id: String, part: String, index: Int, data: ByteArray): Boolean = try {
        app.history.appendChunk(id, part, index, data)
        true
    } catch (_: Exception) { false }

    @JvmStatic fun callback(data: ByteArray): ByteArray? = try {
        val message = Doc(data.decodeToString())
        when (message.text("op")) {
            "activity" -> { app.changes.trySend(Unit); "true" }
            "firewall" -> { app.firewall.wake(); "true" }
            "owner" -> app.owner(message).toString()
            "bindWifi" -> app.bindDeviceWifi(message).toString()
            "deviceState" -> app.deviceReadings.sample().toString()
            "networkOwner" -> app.ipDatabases.value.policyNetworkOwner(message.getString("ip")).let {
                doc("operator" to it.name, "asn" to it.number).toString()
            }
            "country" -> org.json.JSONObject.quote(app.ipDatabases.value.policyCountry(message.getString("ip")))
            "read", "write" -> app.identities.access(message)
            else -> error("Unknown operation")
        }.toByteArray()
    } catch (_: Exception) { null }
}

internal class InvalidSettings(message: String) : Exception(message)
