package se.svahnen.transcribe

import org.junit.Assert.*
import org.junit.Test

class KrokoGatingTest {
    @Test fun emptySwedishNeverProbes() = assertFalse(KrokoGating.probeEnglish("", -2f))
    @Test fun lowLogProbProbes() = assertTrue(KrokoGating.probeEnglish("hej då", -0.6f))
    @Test fun confidentSwedishSkips() = assertFalse(KrokoGating.probeEnglish("jag ska gå hem nu", -0.2f))
    @Test fun englishStopwordsProbe() = assertTrue(KrokoGating.probeEnglish("he was not with them", -0.2f))
    @Test fun swedishMarkersVetoProbe() =
        assertFalse(KrokoGating.probeEnglish("jag och det är the is", -0.2f))
    @Test fun englishWinsWithCoverage() =
        assertTrue(KrokoGating.useEnglish("he was not with them", -0.4f, "he was not with them", -0.3f))
    @Test fun codeSwitchedKeepsSwedish() =
        assertFalse(KrokoGating.useEnglish("jag skickade en pull request igår men nobody", -0.3f, "nobody has reviewed", -0.3f))
    @Test fun marginRuleKept() =
        assertFalse(KrokoGating.useEnglish("he was not with them", -0.2f, "he was not with them", -0.6f))
    @Test fun blankEnglishLoses() = assertFalse(KrokoGating.useEnglish("a b", -0.2f, " ", -0.1f))
}
