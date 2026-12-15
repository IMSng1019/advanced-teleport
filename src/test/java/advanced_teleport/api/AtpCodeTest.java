package advanced_teleport.api;

import advanced_teleport.network.SyncCapacity;
import org.junit.jupiter.api.Test;
import java.util.HashSet;
import static org.junit.jupiter.api.Assertions.*;

class AtpCodeTest {
    @Test void stableIdentifiersAreUniqueAndUsableInFeedback() {
        var ids=new HashSet<String>();
        for(var code:AtpCode.values()) {
            assertTrue(code.id().matches("ATP-[0-9]{4}"));
            assertTrue(ids.add(code.id()));
            assertFalse(code.reason().isBlank());
            assertEquals("["+code.id()+"] "+code.reason(),code.format());
            assertEquals(code==AtpCode.ACCEPTED || code==AtpCode.UNCHANGED,new AtpResult(code,5).accepted());
        }
        assertEquals("ATP-1004",AtpCode.INVALID_CITY.id());
    }

    @Test void legacyStationCodesHaveLosslessCommonResults() {
        for(var wire:StationResult.Code.values()) {
            var old=new StationResult(42,wire,11);
            var common=old.asResult();
            assertEquals(wire.name(),common.code().name());
            assertEquals(old.accepted(),common.accepted());
            assertEquals(old.revision(),common.revision());
            assertEquals(common.reason(),old.reason());
            assertTrue(java.util.Set.of("ACCEPTED","UNCHANGED","STALE_GRAPH","ID_CONFLICT","UNKNOWN_PROVIDER",
                    "DENIED","INVALID_STATION","LIMIT_REACHED","RATE_LIMITED","INTERNAL_ERROR","UNSUPPORTED",
                    "NOT_SYNCED","DISCONNECTED","TIMEOUT").contains(wire.legacy().name()));
        }
    }

    @Test void typedCausesDoNotDependOnExceptionText() {
        assertEquals(AtpCode.INVALID_ROAD,AtpCode.from(new RuntimeException(AtpCode.INVALID_ROAD.invalid("arbitrary"))));
        assertEquals(AtpCode.INVALID_ID,AtpCode.from(AtpCode.INVALID_ID.missing("id")));
        assertEquals(AtpCode.WRONG_THREAD,AtpCode.from(AtpCode.WRONG_THREAD.state("no")));
        assertEquals(AtpCode.LIMIT_REACHED,AtpCode.from(new SyncCapacity.Exceeded("arbitrary")));
        assertEquals(AtpCode.INTERNAL_ERROR,AtpCode.from(new IllegalStateException("INVALID_ROAD")));
    }
}
