package app.aaps.fuse.plugin

import app.aaps.core.interfaces.overview.FuseOverviewSource
import app.aaps.core.keys.interfaces.Preferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Mahlzeit aus Foto (Toni 29.11.2026): das Ergebnis der Foto-Schaetzung - geprueft, hoechstens eine Viertelstunde
 * gueltig, fuer genau einen Druck, ueber einen Neustart erhalten. Alle Zahlen synthetisch.
 */
class MahlzeitFotoTest {

    private var gespeichert = ""
    private val preferences: Preferences = mock()

    init {
        whenever(preferences.get(FuseStringNonKey.MealPhoto)).thenAnswer { gespeichert }
        doAnswer { gespeichert = it.getArgument(1); Unit }.whenever(preferences).put(eq(FuseStringNonKey.MealPhoto), any<String>())
    }

    private val jetzt = 1_800_000_000_000L
    private val minute = 60_000L

    private fun ergebnis(carbsG: Int = 48, absorptionMin: Int = 210, label: String = "Nudeln mit Sosse", scanId: String = "20260101-123000") =
        FuseOverviewSource.MealPhotoResult(carbsG, absorptionMin, label, scanId)

    @Test
    fun `ein Ergebnis wird festgehalten, steht dem Dialog bereit und ueberlebt einen Neustart`() {
        assertTrue(MahlzeitFoto(preferences).aufnehmen(ergebnis(), jetzt))
        // Neue Instanz = Neustart: sie liest den gespeicherten Stand.
        val stand = MahlzeitFoto(preferences).frisch(jetzt + 2 * minute)
        assertEquals(MahlzeitFoto.Stand(48, 210, "Nudeln mit Sosse", 20260101123000L, jetzt), stand)
        assertEquals(ergebnis(), stand!!.ergebnis())
    }

    @Test
    fun `ein Ergebnis gilt hoechstens eine Viertelstunde und nie aus der Zukunft`() {
        val foto = MahlzeitFoto(preferences)
        foto.aufnehmen(ergebnis(), jetzt)
        assertEquals(48, foto.frisch(jetzt + MahlzeitFoto.GUELTIG_MS)?.carbsG)
        assertNull(foto.frisch(jetzt + MahlzeitFoto.GUELTIG_MS + 1L))
        assertNull(foto.frisch(jetzt - minute)) { "Uhr zurueckgestellt: das Ergebnis liegt in der Zukunft" }
    }

    @Test
    fun `ein Druck verbraucht das Ergebnis - es gilt fuer genau eine Mahlzeit`() {
        val foto = MahlzeitFoto(preferences)
        foto.aufnehmen(ergebnis(), jetzt)
        assertEquals(20260101123000L, foto.verbrauchen(jetzt + minute)?.scanId)
        assertNull(foto.frisch(jetzt + minute))
        assertNull(foto.verbrauchen(jetzt + minute))
        assertEquals("", gespeichert)
        // Ein abgelaufenes Ergebnis traegt keine Kennung mehr an den Marker - und ist danach ebenfalls weg.
        foto.aufnehmen(ergebnis(), jetzt)
        assertNull(foto.verbrauchen(jetzt + MahlzeitFoto.GUELTIG_MS + minute))
        assertEquals("", gespeichert)
    }

    @Test
    fun `ohne Antwort bleibt ein frueheres Ergebnis stehen, ein neues ersetzt es`() {
        val foto = MahlzeitFoto(preferences)
        foto.aufnehmen(ergebnis(), jetzt)
        assertFalse(foto.aufnehmen(null, jetzt + minute))
        assertEquals(48, foto.frisch(jetzt + minute)?.carbsG)
        assertTrue(foto.aufnehmen(ergebnis(carbsG = 30, scanId = "20260101-124500"), jetzt + 2 * minute))
        assertEquals(MahlzeitFoto.Stand(30, 210, "Nudeln mit Sosse", 20260101124500L, jetzt + 2 * minute), foto.frisch(jetzt + 3 * minute))
    }

    @Test
    fun `eine KH-Menge ausserhalb der Grenzen oder eine unlesbare Kennung - das Ergebnis gilt als nicht gekommen`() {
        val foto = MahlzeitFoto(preferences)
        foto.aufnehmen(ergebnis(), jetzt)
        for (kaputt in listOf(
            ergebnis(carbsG = 0), ergebnis(carbsG = -5), ergebnis(carbsG = 301),
            ergebnis(scanId = ""), ergebnis(scanId = "20260101123000"), ergebnis(scanId = "2026-01-01 12:30"),
            ergebnis(scanId = "20260101-123000; DROP"), ergebnis(scanId = "00000000-000000"),
        )) {
            assertFalse(foto.aufnehmen(kaputt, jetzt)) { "$kaputt" }
            // Ein ungueltiges Ergebnis loescht auch das fruehere: im Dialog steht dann nichts Falsches.
            assertNull(foto.frisch(jetzt)) { "$kaputt" }
            foto.aufnehmen(ergebnis(), jetzt)
        }
        assertEquals(300, MahlzeitFoto.pruefen(ergebnis(carbsG = 300), jetzt)?.carbsG)
        assertEquals(1, MahlzeitFoto.pruefen(ergebnis(carbsG = 1), jetzt)?.carbsG)
    }

    @Test
    fun `eine Absorptionszeit ausserhalb ihrer Grenzen gilt als nicht angegeben - die KH-Menge bleibt`() {
        for (zeit in listOf(-30, 0, 59, 301, 100_000)) {
            assertEquals(MahlzeitFoto.Stand(48, 0, "Nudeln mit Sosse", 20260101123000L, jetzt), MahlzeitFoto.pruefen(ergebnis(absorptionMin = zeit), jetzt)) { "Zeit $zeit" }
        }
        assertEquals(60, MahlzeitFoto.pruefen(ergebnis(absorptionMin = 60), jetzt)?.absorptionMin)
        assertEquals(300, MahlzeitFoto.pruefen(ergebnis(absorptionMin = 300), jetzt)?.absorptionMin)
    }

    @Test
    fun `der Name ist eine kurze Zeile ohne Steuerzeichen`() {
        assertEquals("Brot mit Kaese", MahlzeitFoto.name("  Brot \t mit   Kaese \n"))
        assertEquals(MahlzeitFoto.MAX_NAME, MahlzeitFoto.name("x".repeat(200)).length)
        assertEquals("", MahlzeitFoto.name(" \n "))
    }

    @Test
    fun `die Kennung geht als Zahl an den Marker und kommt als Text zurueck`() {
        assertEquals(20261231235959L, MahlzeitFoto.scanIdZahl("20261231-235959"))
        assertEquals("20261231-235959", MahlzeitFoto.scanIdText(20261231235959L))
        assertEquals("", MahlzeitFoto.scanIdText(0L))
        assertEquals("", MahlzeitFoto.scanIdText(123L))
        assertNull(MahlzeitFoto.scanIdZahl("abc"))
    }

    @Test
    fun `ein unlesbarer gespeicherter Stand ist kein Ergebnis`() {
        val foto = MahlzeitFoto(preferences)
        for (text in listOf("kein json", "{}", "{\"carbsG\":48}", "{\"carbsG\":900,\"absorptionMin\":0,\"label\":\"x\",\"scanId\":20260101123000,\"receivedTs\":$jetzt}")) {
            gespeichert = text
            assertNull(foto.frisch(jetzt)) { text }
        }
    }
}
