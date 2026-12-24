package ch.sbb.run;

/** Track speeds as a function of the position of the front of a whole train, up to its next stop. */
public final class SpeedLimits {
    private double[] end;
    private double[] limit;
    private final double[] exit;
    /** The cruise speed is not applied below this speed. Zero except where a train should not dawdle. */
    private double[] floor;
    private int size;

    /** Same acceleration, whole-train limits and stopping curve as the driving model. */
    public static double minimumTime(double[] linkEnd, double[] speed, double length,
                                     double acceleration, double braking) {
        return new SpeedLimits(linkEnd, speed, length, braking)
                .time(0, 0, Double.POSITIVE_INFINITY, acceleration, braking);
    }

    /**
     * Link ends are relative to the start of the head link. Earlier links can still constrain the tail.
     * A lower limit applies immediately. A higher one takes effect one train length past the change.
     */
    SpeedLimits(double[] linkEnd, double[] speed, double length, double deceleration) {
        this(linkEnd, speed, length, deceleration, null, 0);
    }

    /**
     * With the lowest cruise speed of every link. It applies while any part of the train is on the link and for
     * {@code response} metres more. The track limits still hold.
     */
    SpeedLimits(double[] linkEnd, double[] speed, double length, double deceleration, double[] slowestCruise,
                double response) {
        end = new double[2 * linkEnd.length];
        limit = new double[end.length];
        int[] slowest = new int[linkEnd.length];
        int first = 0, last = 0;
        double x = 0;
        for (int i = 0; i < linkEnd.length; i++) {
            // A later, slower link makes any earlier faster limit irrelevant.
            while (first < last && speed[slowest[last - 1]] >= speed[i]) last--;
            slowest[last++] = i;
            while (x < linkEnd[i]) {
                int j = slowest[first];
                double expires = linkEnd[j] + length;
                if (expires > x) {
                    x = Math.min(linkEnd[i], expires);
                    if (size == 0 || limit[size - 1] != speed[j]) limit[size++] = speed[j];
                    end[size - 1] = x;
                }
                if (expires <= x) first++;
            }
        }
        floor = new double[size];
        if (slowestCruise != null) splitAtFloors(linkEnd, length + response, slowestCruise);
        // Work back from zero at the stop. This braking curve is independent of cruise speed.
        exit = new double[size];
        for (int i = size - 2; i >= 0; i--) {
            double next = exit[i + 1];
            exit[i] = Math.min(limit[i + 1], Math.sqrt(next * next + 2 * deceleration * (end[i + 1] - end[i])));
        }
    }

    private void splitAtFloors(double[] linkEnd, double beyond, double[] slowestCruise) {
        double stop = end[size - 1];
        var cuts = new java.util.TreeSet<Double>();
        for (int i = 0; i < size; i++) cuts.add(end[i]);
        for (int i = 0; i < linkEnd.length; i++) {
            if (slowestCruise[i] <= 0) continue;
            double start = i == 0 ? 0 : linkEnd[i - 1];
            if (start > 0 && start < stop) cuts.add(start);
            if (linkEnd[i] + beyond > 0 && linkEnd[i] + beyond < stop) cuts.add(linkEnd[i] + beyond);
        }
        double[] ends = cuts.stream().mapToDouble(Double::doubleValue).toArray();
        double[] limits = new double[ends.length], floors = new double[ends.length];
        for (int k = 0, i = 0; k < ends.length; k++) {
            while (end[i] < ends[k]) i++;
            limits[k] = limit[i];
            double from = k == 0 ? Double.NEGATIVE_INFINITY : ends[k - 1];
            for (int j = 0; j < linkEnd.length; j++) {
                double start = j == 0 ? Double.NEGATIVE_INFINITY : linkEnd[j - 1];
                if (start < ends[k] && linkEnd[j] + beyond > from) floors[k] = Math.max(floors[k], slowestCruise[j]);
            }
        }
        end = ends;
        limit = limits;
        floor = floors;
        size = ends.length;
    }

    /** The slowest cruise speed for a train whose front is here. */
    double floorAt(double x) {
        return floor[Math.min(size - 1, segment(x))];
    }

    double distance() {
        return end[size - 1];
    }

    private int segment(double x) {
        int i = 0;
        while (i < size && x >= end[i]) i++;
        return i;
    }

    double limitAt(double x) {
        return limit[segment(x)];
    }

    double maximum(double x) {
        double max = 0;
        for (int i = segment(x); i < size; i++) max = Math.max(max, limit[i]);
        return max;
    }

    /** Integrate acceleration, cruise and braking. On short sections a ramp can span the entire section. */
    double time(double x, double speed, double cruise, double a, double d) {
        double t = 0;
        for (int i = segment(x); i < size; i++) {
            double length = end[i] - x;
            x = end[i];
            double cap = Math.min(limit[i], Math.max(floor[i], cruise));
            double target = Math.min(exit[i], cap);
            double v2 = speed * speed;
            if (v2 - 2 * d * length >= target * target) {
                double next = Math.sqrt(Math.max(0, v2 - 2 * d * length));
                t += (speed - next) / d;
                speed = next;
            } else if (v2 + 2 * a * length <= target * target) {
                double next = Math.sqrt(v2 + 2 * a * length);
                t += (next - speed) / a;
                speed = next;
            } else {
                double up = (cap * cap - v2) / (2 * (speed > cap ? -d : a));
                double down = (cap * cap - target * target) / (2 * d);
                if (up + down <= length) {
                    t += (cap - speed) / (speed > cap ? -d : a) + (length - up - down) / cap + (cap - target) / d;
                } else {
                    double peak = Math.sqrt((d * v2 + a * (target * target + 2 * d * length)) / (a + d));
                    t += (peak - speed) / a + (peak - target) / d;
                }
                speed = target;
            }
        }
        return t;
    }

    /** The time at which the front reaches each of these places, for the same drive as {@link #time}. */
    double[] times(double x, double speed, double cruise, double a, double d, double[] places) {
        double[] result = new double[places.length];
        java.util.Arrays.fill(result, Double.NaN);
        double t = 0;
        for (int i = segment(x); i < size; i++) {
            double begin = x, length = end[i] - x;
            x = end[i];
            double cap = Math.min(limit[i], Math.max(floor[i], cruise));
            double target = Math.min(exit[i], cap);
            double v2 = speed * speed;
            // Up to three phases: change to the cruise speed, cruise, brake.
            double first, accelerate, peak = cap;
            if (v2 - 2 * d * length >= target * target) {
                accelerate = -d;
                first = length;
                peak = Math.sqrt(Math.max(0, v2 - 2 * d * length));
                target = peak;
            } else if (v2 + 2 * a * length <= target * target) {
                accelerate = a;
                first = length;
                peak = Math.sqrt(v2 + 2 * a * length);
                target = peak;
            } else {
                accelerate = speed > cap ? -d : a;
                first = (cap * cap - v2) / (2 * accelerate);
                if (first + (cap * cap - target * target) / (2 * d) > length) {
                    peak = Math.sqrt((d * v2 + a * (target * target + 2 * d * length)) / (a + d));
                    first = (peak * peak - v2) / (2 * a);
                }
            }
            double brake = (peak * peak - target * target) / (2 * d);
            double cruising = Math.max(0, length - first - brake);
            double t1 = (peak - speed) / accelerate, t2 = t1 + (cruising > 0 ? cruising / peak : 0);
            for (int k = 0; k < places.length; k++) {
                double s = places[k] - begin;
                if (!Double.isNaN(result[k]) || s > length && i < size - 1) continue;
                s = Math.max(0, Math.min(s, length));
                if (s <= first) result[k] = t + (Math.sqrt(Math.max(0, v2 + 2 * accelerate * s)) - speed) / accelerate;
                else if (s <= first + cruising) result[k] = t + t1 + (s - first) / peak;
                else result[k] = t + t2 + (peak - Math.sqrt(Math.max(0, peak * peak - 2 * d * (s - first - cruising)))) / d;
            }
            t += t2 + (peak - target) / d;
            speed = target;
        }
        return result;
    }
}
