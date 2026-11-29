package app.aaps.fuse.plugin

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * DER WAECHTER GEGEN FESTE ZAHLEN IN TEXTEN, DIE VON EINSTELLUNGEN ABHAENGEN.
 *
 * ANLASS (ein Geraetefund): der Marker-Dialog nannte die Freigabemenge "in 15 min",
 * waehrend das Freigabe-Fenster deutlich laenger eingestellt war.
 * Die "15" stand fest im Ressourcen-String.
 *
 * WARUM DAS MEHR IST ALS EIN SCHOENHEITSFEHLER: der Satz nennt eine MENGE und
 * eine ZEIT. Stimmt die Zeit nicht, ist die genannte Menge im falschen Zeitraum
 * gedacht - eine Menge in 15 Minuten ist etwas anderes als in einem laengeren Fenster. Und auf
 * genau diesen Satz gruendet der Nutzer eine INSULIN-AUTORISIERUNG, die
 * Modell-Einwaende ueberstimmt.
 *
 * WARUM STATISCH: der Dialog ist Compose-UI - im JVM-Test nicht herstellbar,
 * und Robolectric ist fuer diese Frage bewusst nicht eingefuehrt worden. Die
 * Frage ist ohnehin keine Laufzeitfrage: STEHT EINE FESTE ZAHL IM TEXT?
 *
 * v4: die Texte der Rueckfrage liegen wieder in core/ui (strings_fuse.xml), EIN Dialog fuer den Knopf auf
 * dem Hauptbildschirm und den im FUSE-Reiter; der Mengensatz heisst `fuse_meal_confirm_expectation_only_text`.
 */
class DialogDauerWaechterTest {

    private fun datei(vararg kandidaten: String): File {
        val f = kandidaten.map { File(it) }.firstOrNull { it.exists() }
        requireNotNull(f) { "keine der Dateien gefunden: ${kandidaten.joinToString()}" }
        return f
    }

    private fun uiStrings(): String = datei(
        "../../core/ui/src/androidMain/res/values/strings_fuse.xml",
        "core/ui/src/androidMain/res/values/strings_fuse.xml",
    ).readText()

    /**
     * Der Dialog nennt die Groessenordnung des Kontos als PARAMETER, nicht als Ziffer - die Menge haengt an Kurve,
     * Skalierer und Budgetgrenze, ein fester Wert im Text waere nach der naechsten Einstellung falsch.
     */
    /** Der Text eines Strings ohne seine Attribute - die Uebersetzerhinweise duerfen Beispielzahlen nennen. */
    private fun inhalt(name: String): String {
        val zeile = uiStrings().lines().first { it.contains("name=\"$name\"") }
        return zeile.substringAfter('>').substringBeforeLast("</string>")
    }

    @Test
    fun `der Marker-Dialog nennt die Kontomenge als Parameter`() {
        // Toni 24.10.2026: auch die Knoepfe "Mahlzeit" und "Snack" nennen ihre Menge - als Parameter.
        for (name in listOf(
            "fuse_meal_confirm_expectation_only_text", "fuse_meal_confirm_snack_text",
            "fuse_meal_confirm_expectation_only", "fuse_meal_confirm_snack",
            // Toni 29.11.2026 (kompakter Dialog): die Budget-Zeile nennt ihre Mengen genauso als Parameter.
            "fuse_meal_budget", "fuse_meal_budget_snack", "fuse_meal_input_effect", "fuse_meal_input_effect_snack",
        )) {
            val text = inhalt(name)
            assertTrue(text.contains("%1\$.2f")) { "die Menge fehlt als Parameter: $name = $text" }
            assertFalse(Regex("""\d+([.,]\d+)?\s*U\b""").containsMatchIn(text.replace("%1\$.2f U", ""))) {
                "eine feste Menge im Dialogtext: $name = $text"
            }
        }
    }

    /**
     * Seit der Konsolidierung zwei Wege (Toni): das Konto ("Mahlzeit", seit 24.10.2026 auch "Snack" mit dem kleineren
     * Skalierer) und "Nur Marker - 0 U". Die Nullwahl nennt 0 U unmissverstaendlich, und ein Knopf, der Insulin direkt
     * freigibt, kommt nicht zurueck.
     */
    @Test
    fun `der Dialog kennt nur Konto und Nullwahl`() {
        val s = uiStrings()
        val null0 = s.lines().first { it.contains("fuse_meal_confirm_no_prime\"") }
        assertTrue(null0.contains("0 U")) { "die Nullwahl muss unmissverstaendlich 0 U nennen: $null0" }
        assertTrue(s.contains("fuse_meal_confirm_expectation_only\"")) { "der Knopf fuer das Konto fehlt" }
        assertTrue(s.contains("fuse_meal_confirm_snack\"")) { "der Knopf fuer den Snack fehlt" }
        assertFalse(s.contains("fuse_meal_confirm_release\"")) { "der Freigabe-Knopf der Direktdosis ist zurueck" }
        assertFalse(s.contains("fuse_meal_confirm_upfront\"")) { "eine Direktdosis-Zeile ist zurueck" }
    }

    /**
     * Ohne Konto (keine Kurve, kein Profil oder Modell) sagt der Dialog es ausdruecklich - die Ankuendigung bleibt
     * moeglich, still umgeschaltet wird nichts (Toni).
     */
    @Test
    fun `ohne Konto nennt der Dialog den Grund`() {
        val zeile = uiStrings().lines().first { it.contains("fuse_meal_confirm_no_account\"") }
        assertTrue(zeile.contains("Nur Marker")) { "der Ausweg fehlt im Text: $zeile" }
    }

    /**
     * KEINE FREIGABE-UHR MEHR IN DER ANZEIGE.
     *
     * Zweiter Geraetefund am selben Tag: der FUSE-Reiter zeigte die Freigabe-Uhr gegen die Vorgabe-Konstante
     * `PrimeRelease.WINDOW_MIN` statt gegen die Einstellung - und darunter in derselben Karte eine noch offene
     * Prime-Menge. Konsolidierung 2.0: Sofort-Freigabe und Einstellung sind entfallen, mit ihnen die Uhr. Eine
     * Anzeige, die sie wieder gegen die Konstante rechnet, faellt hier auf.
     */
    @Test
    fun `die Anzeige rechnet nicht gegen die Vorgabe-Konstante`() {
        val src = datei(
            "src/main/kotlin/app/aaps/fuse/plugin/FuseDashboardModel.kt",
            "fuse/plugin/src/main/kotlin/app/aaps/fuse/plugin/FuseDashboardModel.kt",
        ).readText()
        // KOMMENTARE RAUS, bevor gesucht wird: die Begruendung der Aenderung
        // nennt den alten Namen zwangslaeufig, und ein Waechter, der an der
        // Dokumentation seines eigenen Anlasses scheitert, ist unbrauchbar.
        val code = src.lines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            .joinToString(" ")
        assertFalse(Regex("""PrimeRelease\.WINDOW_MIN""").containsMatchIn(code)) {
            "FuseDashboardModel rechnet gegen die Vorgabe statt gegen die Einstellung"
        }
        assertFalse(code.contains("min Freigabe")) { "die Freigabe-Uhr ist zurueck" }
    }
}
