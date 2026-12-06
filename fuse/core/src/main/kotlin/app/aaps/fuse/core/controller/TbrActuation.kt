package app.aaps.fuse.core.controller

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * FAEHRT DIE PUMPE DANACH ANDERS ALS VORHER?
 *
 * Toni 18.08.: "`tbrChanged` muss echte Aktuation bedeuten: neue Rate,
 * Abbruch/Rueckkehr zum Profil oder relevante Laufzeitverlaengerung - nicht
 * lediglich ein nicht-null TBR-Feld."
 *
 * WARUM DAS NICHT EGAL IST. Der Eingriffsstempel entwertet jede offene
 * Prognose, die er ueberholt. Wuerde jede gesetzte TBR als Aenderung zaehlen,
 * stiege er in fast jedem Zyklus - FUSE erneuert die laufende Anforderung
 * regelmaessig, ohne dass sich an der Pumpe etwas tut. Es entstuende nie eine
 * Strecke ohne Eingriff und damit nie lambda-Evidenz. Der Nachweis waere
 * formal korrekt und praktisch tot.
 *
 * DIE UMGEKEHRTE RICHTUNG IST GEFAEHRLICHER. Eine uebersehene Aenderung
 * erfindet Nachweis, wo eingegriffen wurde. Deshalb liefert diese Funktion
 * `null` - "nicht beurteilbar" -, sobald eine der Zahlen unbrauchbar ist, und
 * der Stempel wertet das als Eingriff.
 */
object TbrActuation {

    /**
     * Ab wann eine laengere Laufzeit ein eigener Eingriff ist.
     *
     * Eine Zero-TBR mit 3 Minuten Rest auf 30 zu verlaengern ist KEINE
     * Bestaetigung, sondern 27 zusaetzliche Minuten Zurueckhaltung - eine
     * Bahn, die mit der urspruenglichen Behauptung nichts mehr zu tun hat.
     * Fuenf Minuten sind der kleinste Abstand, der bei Tonis Ein-Minuten-Takt
     * nicht schon durch das normale Nachfuehren entsteht.
     */
    const val DURATION_TOLERANCE_MIN = 5

    /**
     * @param current die LAUFENDE Anforderung, `null` wenn keine laeuft.
     * @param requestRateUPerH die neue Rate, `null` wenn dieser Zyklus keine
     *   TBR anfordert.
     * @param requestDurationMin die neue Laufzeit, `null` wie oben.
     * @param profileBasalUPerH was die Pumpe OHNE TBR faehrt - der
     *   Bezugspunkt, wenn gerade keine laeuft.
     * @param basalStepUPerH die Rasterung der Pumpe. Die halbe Schrittweite
     *   ist die Toleranz: feiner kann die Pumpe nicht unterscheiden, und was
     *   sie nicht unterscheiden kann, hat sie nicht geaendert.
     * @return `true` bei echter Aktuation, `false` bei Bestaetigung des
     *   Laufenden, `null` wenn es sich nicht entscheiden laesst.
     */
    fun changed(
        current: Current?,
        requestRateUPerH: Double?,
        requestDurationMin: Int?,
        profileBasalUPerH: Double,
        basalStepUPerH: Double,
    ): Boolean? {
        if (!profileBasalUPerH.isFinite() || !basalStepUPerH.isFinite() || basalStepUPerH <= 0.0) return null
        current?.let { if (!it.absoluteRateUPerH.isFinite() || it.remainingMin < 0) return null }

        // KEINE ANFORDERUNG heisst: es bleibt, wie es ist. Eine laufende TBR
        // laeuft weiter, sonst faehrt das Profil weiter - in beiden Faellen
        // aendert DIESER Zyklus nichts. Das Auslaufen einer TBR ist kein
        // Eingriff dieses Zyklus, sondern die Folge eines frueheren, der
        // damals gezaehlt wurde.
        if (requestRateUPerH == null || requestDurationMin == null) return false
        if (!requestRateUPerH.isFinite() || requestDurationMin < 0) return null

        // ABBRUCH: Dauer 0 beendet eine laufende TBR - und aendert nur dann
        // etwas, wenn ueberhaupt eine lief.
        if (requestDurationMin == 0) return current != null

        // OHNE LAUFENDE TBR IST JEDE ANFORDERUNG EIN EINGRIFF - auch eine auf
        // Profilhoehe.
        //
        // Das sieht zunaechst zu streng aus (die Pumpe faehrt im selben
        // Moment gleich), ist es aber nicht: eine TBR nagelt die Rate fuer
        // ihre Laufzeit FEST, auch gegen einen Profilwechsel. Ein Profil kann
        // stuendlich wechseln; eine 30-Minuten-TBR ueber eine solche Kante
        // laesst die Pumpe danach anders fahren als ohne sie. Diesen Verlauf
        // kennt der Baustein nicht - also zaehlt er, statt zu raten.
        //
        // Ohne diese Zeile entschiede hier zufaellig die Laufzeitregel weiter
        // unten (30 > 0 + 5), und dieselbe Anforderung mit kurzer Dauer
        // faellte das umgekehrte Urteil. Eine Regel, die vom Zufall ihrer
        // Reihenfolge lebt, ist keine.
        if (current == null) return true

        val faehrtJetzt = current.absoluteRateUPerH
        // Halbe Schrittweite: was unter der Rasterung liegt, kann die Pumpe
        // gar nicht anders fahren.
        if (abs(requestRateUPerH - faehrtJetzt) > basalStepUPerH / 2.0) return true

        // Gleiche Rate - dann entscheidet die Laufzeit. Nur die VERLAENGERUNG
        // zaehlt: eine kuerzere Anforderung nimmt Zurueckhaltung zurueck, und
        // das ist die Richtung, in der die urspruengliche Behauptung eher
        // wieder gilt als weniger.
        val restJetzt = current.remainingMin
        return requestDurationMin > restJetzt + DURATION_TOLERANCE_MIN
    }

    /**
     * DOES THIS REQUEST MAKE THE PUMP GIVE MORE INSULIN THAN NO REQUEST? (F01, Codex review 01.12.2026; rate AND
     * duration since the second review; the basal of the pump and percent TBRs since the review of that version; the
     * stored profile switches since the review of the third version; every minute and not only the whole time since
     * the review of the fourth version)
     *
     * For the publication gate: when the ledger is not durable or holds, a TBR goes out only if it never means more
     * insulin than sending no TBR at all.
     *
     * - WITHOUT the request the running TBR goes on until its end, then the basal. With nothing running it is the
     *   basal from now on.
     * - WITH the request its rate runs for its duration, then the basal. A cancel (duration 0) is the basal from now
     *   on.
     *
     * Both are compared minute by minute up to the later of the two ends. The request means more insulin when
     *
     * 1. its rate is higher in any minute while the running TBR would still run (for example a short burst above the
     *    running rate), or
     * 2. it has given more insulin by the end of ANY minute - the whole time is the last of them. Examples: a shorter
     *    TBR at the same or a lower rate, after which the pump goes back to a HIGHER basal earlier; a zero TBR that
     *    cuts a longer running zero short; a long extension above the basal; a rate above the basal of now before the
     *    basal rises.
     *
     * WHY EVERY MINUTE AND NOT ONLY THE WHOLE TIME (review of the fourth version, `driver_cancels_at_profile_change`).
     * A TBR does not always run to its end. The Medtrum driver cancels a running TBR every time it sets a basal profile
     * in the pump (`MedtrumService.updateBasalsInPump`): at the end of a temporary profile switch, at a later switch,
     * and at one the user starts in a few minutes and nobody knows of now. The next cycle can replace the TBR, and the
     * user can stop it. From that minute on the pump runs the same with and without the request. So less insulin later
     * must not pay for more insulin before - what the request has given by then is all there is. The other way round
     * is fine: less insulin first can pay for more insulin after it.
     *
     * So a real lowering of a raised TBR goes out - also with the usual 30 minutes when the running one has less time
     * left: its rate is not higher, and at no time has it given more. Tolerance: half a pump step on each rate, as in
     * [changed], and half a pump step over the minutes counted for each sum.
     *
     * THE BASAL WITHOUT A TBR is what the pump runs, not what the profile says. Normally both are the same; after a
     * profile switch that has not reached the pump yet, or with the rounding of the pump, they differ.
     * - While the profile basal stays what it is now, the base basal the pump reports counts ([pumpBasalUPerH]). From
     *   the first change of the profile basal on, the profile basal of each minute counts.
     * - When the two differ by more than the tolerance, the pump may take the profile over at any moment. Then the
     *   profile basal of every minute is checked AS WELL, and the request counts as more insulin when either gives
     *   more.
     * - A base basal that is not readable or not positive falls back to the profile basal (as `aapsBasis` in the
     *   runner).
     *
     * A RUNNING PERCENT TBR follows the basal: its rate in a minute is its percentage of the basal of that minute
     * ([Current.percentOfBasal]). An absolute TBR keeps its rate.
     *
     * AS SENT AND AS AAPS DOES IT. AAPS (`LoopPlugin.applyTBRRequest`) does not always set the request as it is:
     * - for a rate less than one pump step from the BASE BASAL OF THE PUMP - not from the profile basal - it sends a
     *   CANCEL;
     * - for the same rate with less than 30 more minutes it lets the running TBR go on.
     * Letting it go on changes nothing. The cancel is checked as well, and the request counts as more insulin when
     * either reading gives more.
     *
     * A STORED PROFILE SWITCH THAT ENDS OR BEGINS in the compared time, or that the pump has not taken over yet
     * ([plannedProfiles]). The profile of now does not know it: asked for the basal of a later minute, it gives the
     * basal of the profile of NOW. AAPS sets the other profile in the pump some time after its moment - its check runs
     * about every five minutes, and a pump that cannot be reached takes longer. So from that minute on the basal can
     * be the old one or the new one, and nobody knows from which minute. The request then counts with the basal that
     * makes it look worst, minute by minute. That covers every moment of the change. This reading comes on top: what
     * counts as more insulin without [plannedProfiles] counts as more with them.
     *
     * @param profileBasalUPerH the profile basal [U/h] in minute `m` from now (`m = 0` is now).
     * @param pumpBasalUPerH the base basal the pump reports now [U/h]; `NaN` = not readable.
     * @param plannedProfiles the other profiles the pump can change to in the next `n` minutes (`n` is the argument),
     *   from the stored profile switches. Empty = none. `null` = they could not be read; then it cannot be decided.
     *   Asked only when there is something to compare and the answer is not "more insulin" already.
     * @return `true` = more insulin, `false` = not more (also when there is no request), `null` = cannot be decided.
     */
    fun raisesDelivery(
        current: Current?,
        requestRateUPerH: Double?,
        requestDurationMin: Int?,
        profileBasalUPerH: (Int) -> Double,
        pumpBasalUPerH: Double,
        basalStepUPerH: Double,
        plannedProfiles: (Int) -> List<PlannedProfile>?,
    ): Boolean? {
        // No request: the pump keeps what it does. This cycle raises nothing.
        if (requestRateUPerH == null || requestDurationMin == null) return false
        if (!basalStepUPerH.isFinite() || basalStepUPerH <= 0.0) return null
        if (!requestRateUPerH.isFinite() || requestRateUPerH < 0.0 || requestDurationMin < 0) return null
        current?.let {
            if (!it.absoluteRateUPerH.isFinite() || it.absoluteRateUPerH < 0.0 || it.remainingMin < 0) return null
            if (it.percentOfBasal != null && (!it.percentOfBasal.isFinite() || it.percentOfBasal < 0.0)) return null
        }
        val rest = current?.remainingMin ?: 0
        val bis = max(requestDurationMin, rest)
        // The profile basal of every minute up to the later end - minute 0 also when there is nothing to compare.
        val profil = DoubleArray(max(bis, 1)) { m -> profileBasalUPerH(m) }
        if (profil.any { !it.isFinite() || it < 0.0 }) return null
        val toleranz = basalStepUPerH / 2.0
        val pumpe = pumpBasalUPerH.takeIf { it.isFinite() && it > 0.0 }
        val basalReihen = if (pumpe == null) listOf(profil) else {
            // The pump keeps what it reports until the profile basal changes for the first time.
            val kante = profil.indexOfFirst { abs(it - profil[0]) > BASAL_EDGE_EPS }.let { if (it < 0) profil.size else it }
            val wiePumpe = DoubleArray(profil.size) { m -> if (m < kante) pumpe else profil[m] }
            if (abs(pumpe - profil[0]) > toleranz) listOf(wiePumpe, profil) else listOf(wiePumpe)
        }
        // AAPS decides against the base basal of the pump alone.
        val aapsBrichtAb = requestDurationMin > 0 && abs(requestRateUPerH - (pumpe ?: profil[0])) < basalStepUPerH
        val mehr = basalReihen.any { basal ->
            val ohne = DoubleArray(bis) { m -> if (current != null && m < rest) current.rateWith(basal[m]) else basal[m] }
            val gesendet = DoubleArray(bis) { m -> if (m < requestDurationMin) requestRateUPerH else basal[m] }
            mehrInsulin(gesendet, ohne, rest, toleranz) ||
                (aapsBrichtAb && mehrInsulin(DoubleArray(bis) { m -> basal[m] }, ohne, rest, toleranz))
        }
        // More insulin with the profile of now: another profile cannot take that back.
        if (mehr) return true
        // Nothing to compare (a cancel while nothing runs): no basal of a later minute counts.
        if (bis == 0) return false
        val geplant = (plannedProfiles(bis) ?: return null).filter { it.fromMin < bis }
        if (geplant.isEmpty()) return false
        // Every basal a minute can have: the ones from above, and each other profile from its first minute on.
        val moeglich = List(bis) { m -> basalReihen.map { it[m] } + geplant.filter { m >= it.fromMin }.map { it.basalUPerH(m) } }
        if (moeglich.any { werte -> werte.any { !it.isFinite() || it < 0.0 } }) return null
        return mehrMitUnguenstigstemBasal(moeglich, current, rest, toleranz) { m, basal -> if (m < requestDurationMin) requestRateUPerH else basal } ||
            (aapsBrichtAb && mehrMitUnguenstigstemBasal(moeglich, current, rest, toleranz) { _, basal -> basal })
    }

    /**
     * Rule 1 and 2 of [raisesDelivery]: a higher rate while the running TBR would still run, or more insulin by the
     * end of any minute. The last minute is the whole compared time.
     */
    private fun mehrInsulin(mit: DoubleArray, ohne: DoubleArray, rest: Int, toleranz: Double): Boolean {
        for (m in 0 until min(rest, mit.size)) if (mit[m] > ohne[m] + toleranz) return true
        // Both sums in U/h times minutes - the factor 1/60 is the same on both sides.
        var summeMit = 0.0
        var summeOhne = 0.0
        for (m in mit.indices) {
            summeMit += mit[m]
            summeOhne += ohne[m]
            // The TBR can end after this minute (see [raisesDelivery]): what it has given by now must not be more.
            if (summeMit > summeOhne + toleranz * (m + 1)) return true
        }
        return false
    }

    /**
     * Rule 1 and 2 of [raisesDelivery] when a minute can have more than one basal ([moeglich], one list for each
     * minute): each minute counts with the basal that makes the request look worst. Whatever the pump really runs in
     * a minute is one of them, so by the end of no minute can the request have given more than counted here.
     *
     * @param mit the rate [U/h] with the request in minute `m`, when the basal of that minute is the second argument.
     */
    private fun mehrMitUnguenstigstemBasal(
        moeglich: List<List<Double>>, current: Current?, rest: Int, toleranz: Double, mit: (Int, Double) -> Double,
    ): Boolean {
        val mehrJeMinute = DoubleArray(moeglich.size) { m ->
            moeglich[m].maxOf { basal ->
                val ohne = if (current != null && m < rest) current.rateWith(basal) else basal
                mit(m, basal) - ohne
            }
        }
        // The same two rules on what the request gives MORE in each minute - so it is compared with nothing.
        return mehrInsulin(mehrJeMinute, DoubleArray(mehrJeMinute.size), rest, toleranz)
    }

    /** From this difference on [U/h] the profile basal of a later minute counts as changed. */
    private const val BASAL_EDGE_EPS = 1e-9

    /**
     * ANOTHER PROFILE THE PUMP CAN CHANGE TO in the compared time (F01, review of the third version): a stored profile
     * switch that is not the running profile. It comes into force when a temporary switch ends or a later one begins,
     * or it is in force already and the pump has not taken it over yet.
     *
     * @param fromMin the first minute from now in which it can be in force (0 = now).
     * @param basalUPerH its basal [U/h] in minute `m` from now.
     */
    class PlannedProfile(val fromMin: Int, val basalUPerH: (Int) -> Double)

    /**
     * Was gerade laeuft.
     *
     * [percentOfBasal] (F01): set for a PERCENT TBR, 100.0 = the basal itself. Its rate then follows the basal of each
     * minute, and [absoluteRateUPerH] is only its rate NOW. `null` = an absolute TBR, which keeps its rate.
     */
    data class Current(val absoluteRateUPerH: Double, val remainingMin: Int, val percentOfBasal: Double? = null) {

        /** The rate of this TBR [U/h] in a minute whose basal is [basalUPerH]. */
        fun rateWith(basalUPerH: Double): Double = percentOfBasal?.let { basalUPerH * it / 100.0 } ?: absoluteRateUPerH
    }
}
