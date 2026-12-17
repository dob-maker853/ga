package de.lichtlokal.tuya

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Datenpunkt-Belegung von Tuya-Leuchtmitteln (Kategorie „dj“). Die Zuordnung folgt der
 * Erkennung in tinytuya (BulbDevice.detect_bulb):
 *  * Typ B (heute üblich): 20 an/aus, 21 Modus, 22 Helligkeit 10–1000, 23 Farbtemp. 0–1000,
 *    24 Farbe als „hhhhssssvvvv“ (H 0–360, S/V 0–1000)
 *  * Typ A (ältere Firmware): 1 an/aus, 2 Modus, 3 Helligkeit 25–255, 4 Farbtemp. 0–255,
 *    5 Farbe als „rrggbbhhhhssvv“
 *  * Typ C (nur Weiß): 1 an/aus, 2 Helligkeit 25–255, 3 Farbtemp. 0–255
 */
enum class BulbScheme(
    val switchDp: String,
    val modeDp: String?,
    val brightnessDp: String,
    val tempDp: String,
    val colourDp: String?,
    val valueMin: Int,
    val valueMax: Int,
    val tempMax: Int,
) {
    B("20", "21", "22", "23", "24", 10, 1000, 1000),
    A("1", "2", "3", "4", "5", 25, 255, 255),
    C("1", null, "2", "3", null, 25, 255, 255);

    companion object {
        fun detect(dps: JsonObject): BulbScheme? = when {
            "20" in dps && "1" !in dps -> B
            "1" in dps && "2" in dps -> {
                val two = dps["2"] as? JsonPrimitive
                if (two != null && two.isString) A else C
            }
            else -> null
        }
    }
}

enum class LightMode { WHITE, COLOUR, OTHER }

/**
 * Normierter Zustand einer Lampe.
 * @param brightness 0..1 (Weißlicht-Helligkeit)
 * @param warmth Farbtemperatur 0..1, wobei 0 = warm und 1 = kalt (so zählt auch Tuya)
 * @param hue Farbton 0..360°, [saturation] und [value] 0..1
 */
data class BulbState(
    val on: Boolean = false,
    val mode: LightMode = LightMode.WHITE,
    val brightness: Float = 1f,
    val warmth: Float = 0.5f,
    val hue: Float = 0f,
    val saturation: Float = 1f,
    val value: Float = 1f,
    val hasTemperature: Boolean = true,
    val hasColour: Boolean = true,
)

object BulbCodec {

    /** @param full true, wenn [dps] eine vollständige Statusabfrage ist (dann werden auch die Fähigkeiten erkannt) */
    fun parse(scheme: BulbScheme, dps: JsonObject, previous: BulbState = BulbState(), full: Boolean = true): BulbState {
        var s = previous
        if (full) s = s.copy(
            hasTemperature = scheme.tempDp in dps,
            hasColour = scheme.colourDp != null && scheme.colourDp in dps,
        )
        dps.bool(scheme.switchDp)?.let { s = s.copy(on = it) }
        scheme.modeDp?.let { dps.str(it) }?.let {
            s = s.copy(mode = when (it) { "white" -> LightMode.WHITE; "colour" -> LightMode.COLOUR; else -> LightMode.OTHER })
        }
        dps.int(scheme.brightnessDp)?.let { s = s.copy(brightness = fromRaw(it, scheme.valueMin, scheme.valueMax)) }
        dps.int(scheme.tempDp)?.let { s = s.copy(warmth = (it.toFloat() / scheme.tempMax).coerceIn(0f, 1f)) }
        scheme.colourDp?.let { dps.str(it) }?.let { hex ->
            parseColour(scheme, hex)?.let { (h, sat, v) -> s = s.copy(hue = h, saturation = sat, value = v) }
        }
        return s
    }

    fun switch(scheme: BulbScheme, on: Boolean): Map<String, JsonElement> =
        mapOf(scheme.switchDp to JsonPrimitive(on))

    /** Weißlicht mit Helligkeit und Farbtemperatur (jeweils 0..1). */
    fun white(scheme: BulbScheme, brightness: Float, warmth: Float?): Map<String, JsonElement> = buildMap {
        put(scheme.switchDp, JsonPrimitive(true))
        scheme.modeDp?.let { put(it, JsonPrimitive("white")) }
        put(scheme.brightnessDp, JsonPrimitive(toRaw(brightness, scheme.valueMin, scheme.valueMax)))
        if (warmth != null) put(scheme.tempDp, JsonPrimitive((warmth.coerceIn(0f, 1f) * scheme.tempMax).roundToInt()))
    }

    /** Farbe; [hue] 0..360, [saturation] und [value] 0..1. */
    fun colour(scheme: BulbScheme, hue: Float, saturation: Float, value: Float): Map<String, JsonElement> {
        val dp = requireNotNull(scheme.colourDp) { "Diese Lampe kann keine Farben" }
        return buildMap {
            put(scheme.switchDp, JsonPrimitive(true))
            scheme.modeDp?.let { put(it, JsonPrimitive("colour")) }
            put(dp, JsonPrimitive(encodeColour(scheme, hue, saturation, value)))
        }
    }

    fun encodeColour(scheme: BulbScheme, hue: Float, saturation: Float, value: Float): String {
        val h = (hue.mod(360f)).roundToInt() % 360
        val s = saturation.coerceIn(0f, 1f)
        // Farb-Helligkeit nie ganz auf 0, sonst wirkt die Lampe „aus“, obwohl sie an ist
        val v = value.coerceIn(0.01f, 1f)
        return if (scheme == BulbScheme.B) {
            "%04x%04x%04x".format(h, (s * 1000).roundToInt(), (v * 1000).roundToInt())
        } else {
            val (r, g, b) = hsvToRgb(h.toFloat(), s, v)
            "%02x%02x%02x%04x%02x%02x".format(r, g, b, h, (s * 255).roundToInt(), (v * 255).roundToInt())
        }
    }

    fun parseColour(scheme: BulbScheme, hex: String): Triple<Float, Float, Float>? = runCatching {
        when {
            scheme == BulbScheme.B && hex.length >= 12 -> Triple(
                hex.substring(0, 4).toInt(16).toFloat(),
                hex.substring(4, 8).toInt(16) / 1000f,
                hex.substring(8, 12).toInt(16) / 1000f,
            )
            hex.length >= 14 -> Triple(
                hex.substring(6, 10).toInt(16).toFloat(),
                hex.substring(10, 12).toInt(16) / 255f,
                hex.substring(12, 14).toInt(16) / 255f,
            )
            else -> null
        }
    }.getOrNull()

    /** HSV (H 0..360, S/V 0..1) nach RGB 0..255. */
    fun hsvToRgb(h: Float, s: Float, v: Float): Triple<Int, Int, Int> {
        val c = v * s
        val hp = (h.mod(360f)) / 60f
        val x = c * (1 - abs(hp.mod(2f) - 1))
        val (r1, g1, b1) = when (hp.toInt()) {
            0 -> Triple(c, x, 0f); 1 -> Triple(x, c, 0f); 2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c); 4 -> Triple(x, 0f, c); else -> Triple(c, 0f, x)
        }
        val m = v - c
        fun f(t: Float) = ((t + m) * 255).roundToInt().coerceIn(0, 255)
        return Triple(f(r1), f(g1), f(b1))
    }

    private fun toRaw(f: Float, min: Int, max: Int) = (min + f.coerceIn(0f, 1f) * (max - min)).roundToInt()
    private fun fromRaw(v: Int, min: Int, max: Int) = ((v - min).toFloat() / (max - min)).coerceIn(0f, 1f)

    private fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** Umrechnung zwischen Tuyas relativer Farbtemperatur (0 = warm … 1 = kalt) und Kelvin. */
object Kelvin {
    fun fromWarmth(warmth: Float, minK: Int, maxK: Int) = (minK + warmth.coerceIn(0f, 1f) * (maxK - minK)).roundToInt()
    fun toWarmth(kelvin: Int, minK: Int, maxK: Int) = ((kelvin - minK).toFloat() / (maxK - minK)).coerceIn(0f, 1f)
}
