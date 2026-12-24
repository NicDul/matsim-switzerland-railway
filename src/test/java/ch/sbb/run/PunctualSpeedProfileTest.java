package ch.sbb.run;

import org.junit.Test;
import org.matsim.api.core.v01.Id;
import org.matsim.pt.transitSchedule.TransitScheduleFactoryImpl;
import org.matsim.pt.transitSchedule.api.Departure;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class PunctualSpeedProfileTest {
    private final TransitScheduleFactoryImpl factory = new TransitScheduleFactoryImpl();

    @Test
    public void pacingAppliesOnlyToThePlannedLegOfOneDeparture() {
        var first = factory.createDeparture(Id.create("a", Departure.class), 0);
        var next = factory.createDeparture(Id.create("b", Departure.class), 3600);
        first.getAttributes().putAttribute("rail.paceFromMetres.2", 10_000);
        assertEquals(10_000, PunctualSpeedProfile.pacingDistance(first, 2), 0);
        assertEquals(50_000, PunctualSpeedProfile.pacingDistance(first, 1), 0);
        assertEquals(50_000, PunctualSpeedProfile.pacingDistance(next, 2), 0);
        assertEquals(50_000, PunctualSpeedProfile.pacingDistance(null, 2), 0);
    }

    @Test
    public void invalidDistancesCannotDisablePacing() {
        var departure = factory.createDeparture(Id.create("a", Departure.class), 0);
        for (Object invalid : new Object[]{-1, 0, Double.NaN, Double.POSITIVE_INFINITY, "ten"}) {
            departure.getAttributes().putAttribute("rail.paceFromMetres.1", invalid);
            assertThrows(IllegalArgumentException.class, () -> PunctualSpeedProfile.pacingDistance(departure, 1));
        }
    }
}
