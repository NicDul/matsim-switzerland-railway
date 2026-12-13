package ch.sbb.run;

/** Track speeds as a function of the position of the front of a whole train, up to its next stop. */
public final class SpeedLimits {
    private final double[] end;
    private final double[] limit;
    private final double[] exit;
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
        // Work back from zero at the stop. This braking curve is independent of cruise speed.
        exit = new double[size];
        for (int i = size - 2; i >= 0; i--) {
            double next = exit[i + 1];
            exit[i] = Math.min(limit[i + 1], Math.sqrt(next * next + 2 * deceleration * (end[i + 1] - end[i])));
        }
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
            double cap = Math.min(limit[i], cruise);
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
}
