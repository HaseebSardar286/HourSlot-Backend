package com.duemet.booking.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderRankingTest {

    private static final double PLATFORM = 4.2;

    @Test
    void manyGoodReviewsBeatOneFiveStar() {
        double proven = ProviderRanking.score(4.7, 200, 0, PLATFORM);
        double single = ProviderRanking.score(5.0, 1, 0, PLATFORM);
        assertTrue(proven > single, "200 x 4.7 should outrank 1 x 5.0");
    }

    @Test
    void higherStarsWinAtEqualCounts() {
        assertTrue(ProviderRanking.score(4.8, 40, 0, PLATFORM) > ProviderRanking.score(4.5, 40, 0, PLATFORM));
    }

    @Test
    void writtenCommentsBreakTiesButCannotBeatBetterStars() {
        double withComments = ProviderRanking.score(4.6, 50, 50, PLATFORM);
        double without = ProviderRanking.score(4.6, 50, 0, PLATFORM);
        double better = ProviderRanking.score(4.8, 50, 0, PLATFORM);
        assertTrue(withComments > without);
        assertTrue(better > withComments);
    }

    @Test
    void noReviewsScoresZero() {
        assertEquals(0.0, ProviderRanking.score(0, 0, 0, PLATFORM));
    }
}
