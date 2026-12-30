package erm;

import java.util.OptionalInt;

record Candidate(String resourceId, double distance) implements Comparable<Candidate> {
    static final int MAX = 4_000_000;
    private static final int[] RADII = {0, 1000, 5000, 10000, 25000, 50000,
            100000, 250000, 500000, 1000000, 2500000, MAX};

    Candidate {
        if (!(distance >= 0 && distance <= MAX)) {
            throw new IllegalArgumentException("Invalid assignment distance");
        }
    }

    static OptionalInt nextRadius(int radius) {
        for (int next : RADII) {
            if (next > radius) return OptionalInt.of(next);
        }
        return OptionalInt.empty();
    }

    @Override
    public int compareTo(Candidate other) {
        int byDistance = Double.compare(distance, other.distance);
        return byDistance != 0 ? byDistance : resourceId.compareTo(other.resourceId);
    }
}
