package ch.sbb.prepare.router;

import ch.sbb.matsim.contrib.railsim.RailsimUtils;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.matsim.api.core.v01.Id;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.vehicles.VehicleType;
import org.matsim.vehicles.Vehicles;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipFile;

/** Resolve once, before routing. The stop positions and the simulation use the same train. */
final class Fleet {
    record Train(double length, double kmh, double acceleration, double braking) {
        Train {
            if (!(length > 0 && kmh > 0 && acceleration > 0 && braking > 0))
                throw new IllegalArgumentException("Invalid rolling stock");
        }

        void addTo(Vehicles vehicles, TransitLine line) {
            var factory = vehicles.getFactory();
            VehicleType type = factory.createVehicleType(Id.create(line.getId(), VehicleType.class));
            type.getCapacity().setStandingRoom(1000);
            type.setLength(length);
            type.setMaximumVelocity(kmh / 3.6);
            type.setNetworkMode("rail");
            RailsimUtils.setTrainAcceleration(type, acceleration);
            RailsimUtils.setTrainDeceleration(type, braking);
            RailsimUtils.setTrainReversible(type, 0.0);
            vehicles.addVehicleType(type);
            for (var route : line.getRoutes().values()) {
                for (var departure : route.getDepartures().values()) {
                    var id = Id.createVehicleId("line_" + line.getName() + "_" + departure.getId());
                    departure.setVehicleId(id);
                    vehicles.addVehicle(factory.createVehicle(id, type));
                }
            }
        }
    }

    private final Map<String, Train> stock = new HashMap<>();
    private final Map<String, String> agency = new HashMap<>();

    private final Map<String, String> category = new HashMap<>();

    Fleet(Path specs, Path gtfs) throws IOException {
        try (var in = Files.newBufferedReader(specs); var rows = CSVFormat.DEFAULT.withFirstRecordAsHeader().parse(in)) {
            for (var r : rows) {
                var train = new Train(Double.parseDouble(r.get("length_m")), Double.parseDouble(r.get("vmax_kmh")),
                        Double.parseDouble(r.get("acceleration")), Double.parseDouble(r.get("deceleration")));
                if (stock.put(r.get(0), train) != null) throw new IllegalArgumentException("Duplicate train " + r.get(0));
            }
        }
        try (var zip = new ZipFile(gtfs.toFile())) {
            var routes = zip.stream().filter(e -> e.getName().endsWith("routes.txt")).findFirst().orElseThrow();
            try (var in = new InputStreamReader(zip.getInputStream(routes), StandardCharsets.UTF_8);
                 var rows = CSVFormat.DEFAULT.withFirstRecordAsHeader().parse(in)) {
                for (var row : rows) {
                    agency.put(row.get(0), row.get("agency_id"));
                    category.put(row.get(0), row.get("route_desc"));
                }
            }
        }
    }

    Train select(String id, String name, int gauge) {
        if (stock.containsKey(id)) return stock.get(id);
        String operator = "@" + agency.get(id);
        if (stock.containsKey(operator)) return stock.get(operator);
        if (gauge == Net.METRE) return stock.get("@metre");
        // Category rules (e.g. IR, IR16) apply only within standard gauge.
        if (gauge == Net.STANDARD) {
            for (int end = name.length(); end > 0; end--) {
                Train train = stock.get(name.substring(0, end));
                if (train != null) return train;
            }
            return stock.getOrDefault(category.get(id), stock.get(""));
        }
        throw new IllegalArgumentException("Missing vehicle for " + id + " (" + name + ")");
    }

    // Also expose the resolved values to the independent audit and the optional solver.
    static void report(Path dest, Map<String, Train> trains) throws IOException {
        try (var csv = new CSVPrinter(Files.newBufferedWriter(dest), CSVFormat.DEFAULT)) {
            csv.printRecord("line_id", "length_m", "vmax_kmh", "acceleration", "deceleration");
            for (var entry : trains.entrySet()) {
                Train train = entry.getValue();
                csv.printRecord(entry.getKey(), train.length, train.kmh, train.acceleration, train.braking);
            }
        }
    }
}
