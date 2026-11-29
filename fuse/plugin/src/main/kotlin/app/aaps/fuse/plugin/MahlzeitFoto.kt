package app.aaps.fuse.plugin

import app.aaps.core.interfaces.overview.FuseOverviewSource
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.fuse.core.controller.EarlySupply
import org.json.JSONObject

/**
 * MAHLZEIT AUS FOTO (Toni 29.11.2026): was die Foto-Schaetzung des Viewers fuer den Mahlzeit-Dialog zurueckgibt.
 *
 * Der Dialog oeffnet die Schaetzung im Viewer; der gibt KH-Menge, Absorptionszeit, einen kurzen Namen und die Kennung
 * des Scans als Ergebnis dieses einen Aufrufs zurueck. Hier wird das Ergebnis geprueft und festgehalten, bis der Dialog
 * es in seine Felder stellt - hoechstens [GUELTIG_MS] lang und fuer genau EINEN Druck.
 *
 * DOSIERT WIRD DAMIT NICHTS: die Zahlen fuellen nur die Felder. Der Druck auf "Mahlzeit" bleibt die Entscheidung, und
 * die Eingabe wird dort wie jede geprueft ([MarkerEingabe.von]). Eine KH-Menge ausserhalb der Grenzen der Eingabe oder
 * eine unlesbare Kennung: das Ergebnis gilt als nicht gekommen - nie ein geratener Ersatz. Eine Absorptionszeit
 * ausserhalb ihrer Grenzen gilt als nicht angegeben; die KH-Menge bleibt.
 */
internal class MahlzeitFoto(private val preferences: Preferences) {

    /**
     * Ein geprueftes Ergebnis mit dem Zeitpunkt seiner Ankunft. [scanId] ist die Kennung des Scans als Zahl
     * (JJJJMMTTHHMMSS) - so steht sie am Marker und im Trail.
     */
    data class Stand(val carbsG: Int, val absorptionMin: Int, val label: String, val scanId: Long, val erhaltenTs: Long) {

        fun ergebnis() = FuseOverviewSource.MealPhotoResult(carbsG, absorptionMin, label, scanIdText(scanId))
    }

    private val sperre = Any()

    /**
     * Haelt das Ergebnis fest. `null` (der Viewer wurde ohne Antwort verlassen) laesst ein frueheres stehen - es gilt
     * weiter bis zu seinem Ablauf; ein ungueltiges loescht es. @return ob dieses Ergebnis festgehalten wurde
     */
    fun aufnehmen(ergebnis: FuseOverviewSource.MealPhotoResult?, jetzt: Long): Boolean = synchronized(sperre) {
        if (ergebnis == null) return false
        val stand = pruefen(ergebnis, jetzt)
        preferences.put(FuseStringNonKey.MealPhoto, stand?.let(::zuJson) ?: "")
        stand != null
    }

    /** Das frische Ergebnis fuer den Dialog; `null` = keines oder abgelaufen. */
    fun frisch(jetzt: Long): Stand? = synchronized(sperre) { laden()?.takeIf { gilt(it, jetzt) } }

    /**
     * Ein Druck auf den Marker verbraucht das Ergebnis: es gilt fuer genau eine Mahlzeit. @return das frische, wenn es
     * eines gab - seine Kennung gehoert dann zu diesem Marker
     */
    fun verbrauchen(jetzt: Long): Stand? = synchronized(sperre) {
        val stand = laden() ?: return null
        preferences.put(FuseStringNonKey.MealPhoto, "")
        stand.takeIf { gilt(it, jetzt) }
    }

    private fun laden(): Stand? {
        val text = preferences.get(FuseStringNonKey.MealPhoto)
        if (text.isBlank()) return null
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        return runCatching {
            val roh = FuseOverviewSource.MealPhotoResult(
                carbsG = o.getInt("carbsG"), absorptionMin = o.getInt("absorptionMin"), label = o.optString("label"),
                scanId = scanIdText(o.getLong("scanId")),
            )
            pruefen(roh, o.getLong("receivedTs"))
        }.getOrNull()
    }

    private fun zuJson(s: Stand): String = JSONObject()
        .put("carbsG", s.carbsG).put("absorptionMin", s.absorptionMin).put("label", s.label)
        .put("scanId", s.scanId).put("receivedTs", s.erhaltenTs).toString()

    companion object {

        /** So lange gilt ein Ergebnis [ms] - die Mahlzeit steht auf dem Tisch. */
        const val GUELTIG_MS = 15 * 60_000L

        /** Der laengste Name, der in den Dialog und in die Ablage geht. */
        const val MAX_NAME = 40

        private val SCAN_ID = Regex("[0-9]{8}-[0-9]{6}")

        /** Gilt das Ergebnis zur Zeit [jetzt] noch? Eines aus der Zukunft (Uhr verstellt) gilt nicht. */
        fun gilt(s: Stand, jetzt: Long): Boolean = jetzt - s.erhaltenTs in 0..GUELTIG_MS

        /** Die Pruefung an EINER Stelle; `null` = das Ergebnis gilt als nicht gekommen. */
        fun pruefen(e: FuseOverviewSource.MealPhotoResult, jetzt: Long): Stand? {
            if (e.carbsG !in 1..EarlySupply.MAX_INPUT_CARBS_G) return null
            val id = scanIdZahl(e.scanId) ?: return null
            val zeit = e.absorptionMin.takeIf { it in EarlySupply.MIN_COURSE_ABSORPTION_MIN..EarlySupply.MAX_INPUT_ABSORPTION_MIN } ?: 0
            return Stand(e.carbsG, zeit, name(e.label), id, jetzt)
        }

        /** Die Kennung eines Scans ("JJJJMMTT-HHMMSS") als Zahl; `null` = keine gueltige Kennung. */
        fun scanIdZahl(text: String): Long? =
            text.trim().takeIf { SCAN_ID.matches(it) }?.replace("-", "")?.toLongOrNull()?.takeIf { it > 0L }

        /** Die Kennung wieder als Text; eine Zahl, die keine Kennung ist, ergibt den leeren Text. */
        fun scanIdText(zahl: Long): String {
            val ziffern = zahl.toString()
            return if (zahl <= 0L || ziffern.length != 14) "" else ziffern.substring(0, 8) + "-" + ziffern.substring(8)
        }

        /** Der Name fuer den Dialog: eine Zeile, ohne Steuerzeichen, hoechstens [MAX_NAME] Zeichen. */
        fun name(text: String): String =
            text.filter { !it.isISOControl() }.trim().replace(Regex(" {2,}"), " ").take(MAX_NAME).trim()
    }
}
