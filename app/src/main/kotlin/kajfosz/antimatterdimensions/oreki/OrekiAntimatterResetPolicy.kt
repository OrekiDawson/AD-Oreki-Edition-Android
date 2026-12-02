package kajfosz.antimatterdimensions.oreki

/** Additional MOD retention only; original retention and reset behavior remain authoritative. */
object OrekiAntimatterResetPolicy {
    @JvmStatic
    fun allowsAdditionalRetention(
        eligibleReset: Boolean,
        forced: Boolean,
        effarig: Boolean?,
        otherCelestial: Boolean?,
        doomed: Boolean?,
        normalChallenge: Boolean?,
        infinityChallenge: Boolean?,
        eternityChallenge: Boolean?,
    ): Boolean {
        if (!eligibleReset || forced) return false
        if (effarig == true) return true
        if (effarig == null) return false
        return otherCelestial == false && doomed == false && normalChallenge == false &&
            infinityChallenge == false && eternityChallenge == false
    }
}
