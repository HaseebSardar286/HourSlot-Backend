package com.duemet.booking.services;

/**
 * "Best" ranking for providers, based on Duemet's own reviews.
 *
 * A plain average would put one 5-star review above two hundred 4.7-star reviews, so the
 * average is pulled toward the platform-wide average until a business has enough reviews
 * (a Bayesian average). Reviews with a written comment add a small, capped bonus.
 */
public final class ProviderRanking {

    /** Reviews needed before a business's own average counts as much as the platform average. */
    public static final int PRIOR_WEIGHT = 5;
    /** The most the written-comment bonus can add, in stars. */
    public static final double MAX_COMMENT_BONUS = 0.1;

    private ProviderRanking() {}

    public static double score(double average, int count, int withComment, double platformAverage) {
        if (count <= 0) {
            return 0.0;
        }
        double v = count;
        double m = PRIOR_WEIGHT;
        double bayes = (v / (v + m)) * average + (m / (v + m)) * platformAverage;
        double commentShare = Math.min(1.0, Math.max(0, withComment) / v);
        double confidence = v / (v + m);
        return bayes + MAX_COMMENT_BONUS * commentShare * confidence;
    }
}
