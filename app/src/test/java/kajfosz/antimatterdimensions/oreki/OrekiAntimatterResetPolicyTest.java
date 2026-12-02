package kajfosz.antimatterdimensions.oreki;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public class OrekiAntimatterResetPolicyTest {
    private boolean keep(boolean eligible, boolean forced, Boolean effarig, Boolean celestial,
            Boolean doomed, Boolean normal, Boolean infinity, Boolean eternity) {
        return OrekiAntimatterResetPolicy.allowsAdditionalRetention(
            eligible, forced, effarig, celestial, doomed, normal, infinity, eternity);
    }

    @Test public void ordinaryResetAndEveryRestriction() {
        assertTrue(keep(true, false, false, false, false, false, false, false));
        assertFalse(keep(false, false, false, false, false, false, false, false));
        assertFalse(keep(true, true, false, false, false, false, false, false));
        assertFalse(keep(true, false, false, true, false, false, false, false));
        assertFalse(keep(true, false, false, false, true, false, false, false));
        assertFalse(keep(true, false, false, false, false, true, false, false));
        assertFalse(keep(true, false, false, false, false, false, true, false));
        assertFalse(keep(true, false, false, false, false, false, false, true));
    }

    @Test public void effarigExceptionDoesNotOverrideForcedOrIneligible() {
        assertTrue(keep(true, false, true, true, true, true, true, true));
        assertFalse(keep(true, true, true, true, true, true, true, true));
        assertFalse(keep(false, false, true, true, true, true, true, true));
    }

    @Test public void unknownFieldsFailClosedOutsideEffarig() {
        assertFalse(keep(true, false, null, false, false, false, false, false));
        assertFalse(keep(true, false, false, null, false, false, false, false));
        assertFalse(keep(true, false, false, false, null, false, false, false));
        assertFalse(keep(true, false, false, false, false, null, false, false));
        assertFalse(keep(true, false, false, false, false, false, null, false));
        assertFalse(keep(true, false, false, false, false, false, false, null));
        assertTrue(keep(true, false, true, null, null, null, null, null));
    }
}
