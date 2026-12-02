package kajfosz.antimatterdimensions.oreki;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public class OrekiGamePaceTest {
    @Test
    public void eternityNeedsSettlementEvidenceAndUnknownDoesNotInventAStage() {
        assertEquals(Boolean.FALSE, OrekiGamePace.eternityStage(0, 0L, 0));
        assertEquals(Boolean.TRUE, OrekiGamePace.eternityStage(1, 0L, 0));
        assertEquals(Boolean.TRUE, OrekiGamePace.eternityStage(0, 1L, 0));
        assertEquals(Boolean.TRUE, OrekiGamePace.eternityStage(0, 0L, 1));
        assertEquals(Boolean.TRUE, OrekiGamePace.eternityStage(1, null, null));
        assertNull(OrekiGamePace.eternityStage(null, 0L, 0));
        assertNull(OrekiGamePace.eternityStage(0, null, 0));
        assertNull(OrekiGamePace.eternityStage(0, 0L, null));
        assertNull(OrekiGamePace.eternityStage(-1, 0L, 0));
    }

    @Test
    public void stageFollowsActualProgressAndResetPriority() {
        assertEquals(32.0, OrekiGamePace.stageTargetSpeed(false, false, false, false, false, false), 0.0);
        assertEquals(40.0, OrekiGamePace.stageTargetSpeed(false, false, false, false, true, false), 0.0);
        assertEquals(40.0, OrekiGamePace.stageTargetSpeed(false, false, false, false, false, true), 0.0);
        assertEquals(40.0, OrekiGamePace.stageTargetSpeed(false, false, false, false, null, true), 0.0);
        assertNull(OrekiGamePace.stageTargetSpeed(false, false, false, false, null, false));
        assertNull(OrekiGamePace.stageTargetSpeed(false, false, false, false, false, null));
        assertEquals(420.0, OrekiGamePace.stageTargetSpeed(true, false, false, false, false, false), 0.0);
        assertEquals(40.0, OrekiGamePace.stageTargetSpeed(true, true, false, false, false, false), 0.0);
        assertEquals(7.0, OrekiGamePace.stageTargetSpeed(false, false, true, false, false, false), 0.0);
        assertEquals(6000.0, OrekiGamePace.stageTargetSpeed(false, false, false, true, false, false), 0.0);
        assertEquals(40.0, OrekiGamePace.stageTargetSpeed(null, true, false, false, false, false), 0.0);
        assertEquals(7.0, OrekiGamePace.stageTargetSpeed(null, null, true, false, false, false), 0.0);
        assertEquals(6000.0, OrekiGamePace.stageTargetSpeed(null, null, null, true, false, false), 0.0);
        assertNull(OrekiGamePace.stageTargetSpeed(null, false, false, false, false, false));
        assertNull(OrekiGamePace.stageTargetSpeed(true, null, false, false, false, false));
        assertNull(OrekiGamePace.stageTargetSpeed(true, true, null, false, false, false));
        assertNull(OrekiGamePace.stageTargetSpeed(true, true, false, null, false, false));
    }

    @Test
    public void unreadableStateKeepsOnlyTheSamePlayersLastSpeed() {
        StageSpeedMemory memory = new StageSpeedMemory();
        Object first = new Object();
        Object second = new Object();
        assertEquals(32.0, memory.resolve(first, null), 0.0);
        assertEquals(420.0, memory.resolve(first, 420.0), 0.0);
        assertEquals(420.0, memory.resolve(first, null), 0.0);
        assertEquals(32.0, memory.resolve(second, null), 0.0);
        assertEquals(7.0, memory.resolve(second, 7.0), 0.0);
        assertEquals(32.0, memory.resolve(null, null), 0.0);
        assertEquals(32.0, memory.resolve(second, null), 0.0);
        assertEquals(6000.0, memory.resolve(second, 6000.0), 0.0);
        assertEquals(32.0, memory.resolve(second, 32.0), 0.0);
    }

    @Test
    public void onlyFinitePositiveStoredSpeedsAreAccepted() {
        assertTrue(OrekiGamePace.isValidStoredSpeed(3000f));
        assertTrue(OrekiGamePace.isValidStoredSpeed(500000f));
        assertTrue(OrekiGamePace.isValidStoredSpeed(Float.MIN_VALUE));
        assertFalse(OrekiGamePace.isValidStoredSpeed(0f));
        assertFalse(OrekiGamePace.isValidStoredSpeed(Float.NaN));
        assertFalse(OrekiGamePace.isValidStoredSpeed(Float.POSITIVE_INFINITY));
    }
}
