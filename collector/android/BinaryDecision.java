package com.nyangi.proctor.collector;

/** Replay of a matched, single offline linear profile from A. */
public final class BinaryDecision {
    public enum Verdict { NORMAL, ANOMALY }
    private BinaryDecision() {}

    public static Verdict evaluate(double bias, double[] weights, double[] features) {
        if (weights == null || features == null || weights.length == 0 ||
                weights.length != features.length) {
            throw new IllegalArgumentException("Profile and inputs must match");
        }
        double margin = bias;
        for (int i = 0; i < weights.length; i++) margin += weights[i] * features[i];
        if (!Double.isFinite(margin)) throw new IllegalArgumentException("Invalid observation");
        return margin >= 0 ? Verdict.ANOMALY : Verdict.NORMAL;
    }
}
