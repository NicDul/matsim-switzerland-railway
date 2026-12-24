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
    public void aSinglePlatformCodeCannotPlaceTwoTrains() throws Exception {
        var ways = folder.newFile().toPath();
        Files.writeString(ways, """
                way_id,klass,railway,gauge,maxspeed,maxspeed_forward,maxspeed_backward,track_ref,usage,passenger_lines,ref,operator,service
                10,yard,narrow_gauge,1000,,,,1,,,,,
                11,yard,narrow_gauge,1000,,,,2,,,,,
                12,yard,narrow_gauge,1000,,,,,,,,,
                13,main,rail,1435,,,,3,,,,,
                """);
        var net = new Net();
        net.readWays(ways.toString());
        net.nLinks = 8;
        net.nx = new double[]{0, 100, 0, 100, 0, 100, 0, 100};
        net.ny = new double[]{0, 0, 5, 5, 10, 10, 15, 15};
        net.lFrom = new int[]{0, 1, 2, 3, 4, 5, 6, 7};
        net.lTo = new int[]{1, 0, 3, 2, 5, 4, 7, 6};
        net.rev = new int[]{1, 0, 3, 2, 5, 4, 7, 6};
        net.lWay = new int[]{0, 0, 1, 1, 2, 2, 3, 3};
        net.inGraph = new boolean[]{true, true, true, true, true, true, true, true};
        var stations = folder.newFile().toPath();
        Files.writeString(stations, """
                stop_id,platform_code,method,way_ids
                1,,none,
                1:0:1,1,track_ref,10
                2:0:1,1,track_ref,10
                2:0:2,2,none,
                """);
        var stops = new Stops(net, stations);
        var factory = new org.matsim.pt.transitSchedule.TransitScheduleFactoryImpl();
        java.util.function.Function<String, java.util.List<Integer>> beside = id -> stops.besideOnlyPlatform(
                factory.createTransitStopFacility(org.matsim.api.core.v01.Id.create(id, org.matsim.pt.transitSchedule.api.TransitStopFacility.class),
                        new org.matsim.api.core.v01.Coord(50, 0), false), Net.METRE, 120).stream().map(Router.Choice::link).toList();
        // Only the other numbered track of the same gauge is a second platform.
        assertEquals(java.util.List.of(2, 3), beside.apply("1:0:1"));
        assertEquals("this station tells its platforms apart", java.util.List.of(), beside.apply("2:0:1"));
    }

    @Test
    public void platformPositionsShowThatTheMapRenumberedTheTracks() throws Exception {
        // The timetable calls the tracks at y=0 and y=8 platforms 2 and 3. The map now calls them 1 and 2.
        assertEquals("[10] [11]", renumbered(0.5, 8.5));
        assertEquals("a point between two tracks proves nothing", "[11] []", renumbered(4, 8.5));
        assertEquals("both points lie on one track", "[11] []", renumbered(8, 8.5));
    }

    private String renumbered(double second, double third) throws Exception {
        var ways = folder.newFile().toPath();
        Files.writeString(ways, """
                way_id,klass,railway,gauge,maxspeed,maxspeed_forward,maxspeed_backward,track_ref,usage,passenger_lines,ref,operator,service
                10,main,rail,1435,,,,1,,,,,
                11,main,rail,1435,,,,2,,,,,
                """);
        var net = new Net();
        net.readWays(ways.toString());
        net.nLinks = 2;
        net.nx = new double[]{0, 100, 0, 100};
        net.ny = new double[]{0, 0, 8, 8};
        net.lFrom = new int[]{0, 2};
        net.lTo = new int[]{1, 3};
        net.lWay = new int[]{0, 1};
        net.inGraph = new boolean[]{true, true};
        var stations = folder.newFile().toPath();
        Files.writeString(stations, "stop_id,platform_code,method,x,y,way_ids\n"
                + "1:0:2,2,track_ref,50," + second + ",11\n1:0:3,3,none,50," + third + ",\n");
        var stops = new Stops(net, stations);
        return names(net, stops.platform("1:0:2")) + " " + names(net, stops.platform("1:0:3"));
    }

    private static java.util.List<Long> names(Net net, Stops.Platform platform) {
        return java.util.stream.LongStream.of(10, 11).filter(way -> platform.ways().contains(net.wayIndex(way))).boxed().toList();
    }

    @Test
    public void trainsOnATrackOverruleTheGuessFromItsPosition() throws Exception {
        // 0 -10- 1 -11- 2 -12- 3 is one track with a siding 13 from 2 to 4. Even links run east.
        var ways = folder.newFile().toPath();
        Files.writeString(ways, """
                way_id,klass,railway,gauge,maxspeed,maxspeed_forward,maxspeed_backward,track_ref,usage,passenger_lines,ref,operator,service
                10,main,rail,1435,,,,,,,,,
                11,main,rail,1435,,,,,,,,,
                12,main,rail,1435,,,,,,,,,
                13,siding,rail,1435,,,,,,,,,
                """);
        // The guess for way 10 says east. Trains on way 12 run west, which its own order calls forward.
        assertEquals(-1, direction(ways.toString(), 1, 600));
        assertEquals("trains agree with the guess", 1, direction(ways.toString(), -1, 600));
        assertEquals("trains run both ways", 1, direction(ways.toString(), 0, 600));
        assertEquals("too far away", 1, direction(ways.toString(), 1, 1200));
    }

    private static int direction(String ways, int trains, float metres) throws Exception {
        var net = new Net();
        net.readWays(ways);
        net.nLinks = 8;
        net.nNodes = 5;
        net.lFrom = new int[]{0, 1, 1, 2, 2, 3, 2, 4};
        net.lTo = new int[]{1, 0, 2, 1, 3, 2, 4, 2};
        net.outStart = new int[]{0, 1, 3, 6, 7, 8};
        net.outLinks = new int[]{0, 1, 2, 3, 4, 6, 5, 7};
        net.lWay = new int[]{0, 0, 1, 1, 2, 2, 3, 3};
        net.lLen = new float[]{100, 100, metres, metres, 100, 100, 100, 100};
        net.fwd = new boolean[]{true, false, true, false, false, true, true, false};
        net.isJunction = new boolean[5];
        net.inGraph = new boolean[]{true, true, true, true, true, true, true, true};
        net.wayDirRaw = new byte[]{1, 0, (byte) trains, 0};
        net.wayDirConfRaw = new float[]{0.95f, 0, 0.95f, 0};
        net.wayBoth = new boolean[]{false, false, trains == 0, false};
        net.wayDirGeometry = new boolean[]{true, false, false, false};
        net.correctGeometry(0.6);
        return net.wayDirRaw[0];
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

    @Test
    public void aTrainStopsAtThePlatformNotAtTheEndOfALongTrack() throws Exception {
        // 0 -a- 1 -b- 2, then a switch at 2 to 3 and 4. Link b is 1.1 km and starts 76 m past the platform.
        var ways = folder.newFile().toPath();
        Files.writeString(ways, """
                way_id,klass,railway,gauge,maxspeed,maxspeed_forward,maxspeed_backward,track_ref,usage,passenger_lines,ref,operator,service
                10,main,rail,1435,,,,,,,,,
                """);
        var net = new Net();
        net.readWays(ways.toString());
        net.nNodes = 5;
        net.nLinks = 8;
        net.nx = new double[]{-500, 0, 1100, 1300, 1300};
        net.ny = new double[]{0, 0, 0, 50, -50};
        net.lFrom = new int[]{0, 1, 1, 2, 2, 3, 2, 4};
        net.lTo = new int[]{1, 0, 2, 1, 3, 2, 4, 2};
        net.rev = new int[]{1, 0, 3, 2, 5, 4, 7, 6};
        net.lWay = new int[8];
        net.inGraph = new boolean[8];
        java.util.Arrays.fill(net.inGraph, true);
        net.inStart = new int[]{0, 1, 3, 6, 7, 8};
        net.inLinks = new int[]{1, 0, 3, 2, 5, 7, 4, 6};
        var stations = folder.newFile().toPath();
        Files.writeString(stations, "stop_id,platform_code,method,x,y,way_ids\n");
        var stops = new Stops(net, stations);
        var platform = new org.matsim.api.core.v01.Coord(76, 5);
        assertEquals("eastbound stops at node 1, not 1 km later", 0, stops.stoppingLink(2, platform));
        assertEquals("westbound already stops at node 1", 3, stops.stoppingLink(3, platform));
        // Coming off the switch there is more than one track behind: keep the link.
        assertEquals(5, stops.stoppingLink(5, new org.matsim.api.core.v01.Coord(1290, 45)));
        var east = new org.matsim.api.core.v01.Coord(1000, 5);
        assertEquals("the end of the long link is nearest", 2, stops.stoppingLink(2, east));
    }

    @Test
    public void aCrossingTrainMayUseAnotherPublishedPlatformOfTheStation() throws Exception {
        // Sembrancher: tracks 1 and 2 side by side, both trains published on track 1.
        var ways = folder.newFile().toPath();
        Files.writeString(ways, """
                way_id,klass,railway,gauge,maxspeed,maxspeed_forward,maxspeed_backward,track_ref,usage,passenger_lines,ref,operator,service
                10,branch,rail,1435,,,,1,,,,,
                11,branch,rail,1435,,,,2,,,,,
                12,branch,rail,1435,,,,,,,,,
                """);
        var net = new Net();
        net.readWays(ways.toString());
        net.nNodes = 6;
        net.nLinks = 6;
        net.nx = new double[]{0, 100, 0, 100, 0, 100};
        net.ny = new double[]{0, 0, 5, 5, 400, 400};
        net.lFrom = new int[]{0, 1, 2, 3, 4, 5};
        net.lTo = new int[]{1, 0, 3, 2, 5, 4};
        net.rev = new int[]{1, 0, 3, 2, 5, 4};
        net.lWay = new int[]{0, 0, 1, 1, 2, 2};
        net.inGraph = new boolean[6];
        java.util.Arrays.fill(net.inGraph, true);
        var stations = folder.newFile().toPath();
        Files.writeString(stations, "stop_id,platform_code,method,x,y,way_ids\n"
                + "1:0:1,1,track_ref,50,0,10\n1:0:2,2,track_ref,50,5,11\n");
        var stops = new Stops(net, stations);
        var factory = new org.matsim.pt.transitSchedule.TransitScheduleFactoryImpl();
        var one = factory.createTransitStopFacility(org.matsim.api.core.v01.Id.create("1:0:1",
                org.matsim.pt.transitSchedule.api.TransitStopFacility.class), new org.matsim.api.core.v01.Coord(50, 0), false);
        var links = stops.otherPlatforms(one, Net.STANDARD, 7).stream().map(Router.Choice::link).sorted().toList();
        assertEquals("track 2 in both directions, not track 1 or the far track", java.util.List.of(2, 3), links);
        var unknown = factory.createTransitStopFacility(org.matsim.api.core.v01.Id.create("2",
                org.matsim.pt.transitSchedule.api.TransitStopFacility.class), new org.matsim.api.core.v01.Coord(50, 0), false);
        assertEquals(java.util.List.of(), stops.otherPlatforms(unknown, Net.STANDARD, 7));
    }
}
