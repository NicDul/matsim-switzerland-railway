package ch.sbb.prepare.router;

import java.nio.file.Files;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;

public class NetTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void stationNamesCanContainCommas() throws Exception {
        var csv = folder.newFile().toPath();
        Files.writeString(csv, """
                stop_id,platform_code,name,method,way_ids
                8503059,,"Zürich Stadelhofen, Bahnhof",none,
                """);
        var stops = new Stops(new Net(), csv);
        assertEquals("none", stops.platform("8503059").method());
    }

    @Test
    public void aStopMarkerBetweenTheTracksDoesNotIdentifyTheOnlyPlatform() throws Exception {
        var ways = folder.newFile().toPath();
        Files.writeString(ways, """
                way_id,klass,railway,gauge,maxspeed,maxspeed_forward,maxspeed_backward,track_ref,usage,passenger_lines,ref,operator,service
                10,main,rail,1435,,,,1,,,,,
                11,narrow_gauge,narrow_gauge,1000,,,,,,,,,
                12,main,rail,1435,,,,1,,,,,
                13,main,rail,1435,,,,2,,,,,
                15,main,rail,1435,,,,,,,,,
                """);
        var net = new Net();
        net.readWays(ways.toString());
        var stations = folder.newFile().toPath();
        Files.writeString(stations, """
                stop_id,platform_code,method,way_ids
                1:0:1,1,track_ref,10
                2:0:1,1,stop_node,11
                3:0:1,1,track_ref,12
                3:0:2,2,track_ref,13
                4:0:1,1,stop_node,15
                """);
        var stops = new Stops(net, stations);
        assertArrayEquals(new int[]{net.wayIndex(10), net.wayIndex(15)}, stops.solePlatformWays().stream().toArray());
    }

    @Test
    public void converterRoadAndTaxiLanesAreNotTracks() throws Exception {
        var xml = folder.newFile().toPath();
        Files.writeString(xml, """
                <network>
                    <nodes>
                        <node id="1" x="0" y="0"/>
                        <node id="2" x="50" y="0"/>
                    </nodes>
                    <links>
                        <link id="12" from="1" to="2" length="50" freespeed="30" modes="rail"/>
                        <link id="140596_spec" from="1" to="2" length="50" freespeed="10" modes="pt,taxi"/>
                        <link id="13" from="1" to="2" length="50" freespeed="15" modes="light_rail"/>
                        <link id="14" from="2" to="1" length="50" freespeed="30" modes="pt,rail"/>
                    </links>
                </network>
                """);
        var network = new Net();
        network.readNetwork(xml.toString());
        assertArrayEquals(new long[]{12, 14}, network.linkId);
    }

    @Test
    public void tracksOnlyAcceptTrainsWithCompatibleWheelSpacing() {
        assertEquals(Net.STANDARD, Net.gauges("rail", ""));
        assertEquals(Net.STANDARD, Net.gauges("rail", "1435"));
        assertEquals(Net.METRE, Net.gauges("narrow_gauge", "1000"));
        assertEquals(Net.METRE | Net.STANDARD, Net.gauges("rail", "1000;1435"));
        assertEquals(0, Net.gauges("narrow_gauge", "800"));
        assertEquals(0, Net.gauges("narrow_gauge", ""));
        assertEquals(Net.METRE, Net.gauges("tram", "1000"));
        assertEquals(0, Net.gauges("tram", ""));
        assertEquals(Net.M1200, Net.gauges("narrow_gauge", "1200"));
        assertEquals(0, Net.gauges("rail", "11000"));
    }

    @Test
    public void separateLargeNodeIdsInBothDirectionAndTurnTables() {
        assertNotEquals(Net.key3(1, 2, 524289), Net.key3(1, 3, 1));
        assertThrows(IllegalArgumentException.class, () -> Net.key3(1, 2, 1 << 21));
    }

    @Test
    public void stationCanBeBesideTheEndOfAVeryLongLink() {
        var net = new Net();
        net.nLinks = 1;
        net.nx = new double[]{0, 1800};
        net.ny = new double[]{0, 0};
        net.lFrom = new int[]{0};
        net.lTo = new int[]{1};
        net.inGraph = new boolean[]{true};
        assertEquals(java.util.List.of(0), net.near(1770, 1.5));
        assertEquals(java.util.List.of(), net.near(1770, 251));
    }
}
