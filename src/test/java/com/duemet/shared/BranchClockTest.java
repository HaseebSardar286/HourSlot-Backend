package com.duemet.shared;

import com.duemet.organization.model.Branch;
import com.duemet.shared.util.BranchClock;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BranchClockTest {

    @Test
    void offsetInputIsConvertedToBranchLocalTime() {
        Branch karachi = Branch.builder().timezone("Asia/Karachi").build(); // UTC+5
        assertEquals(LocalDateTime.of(2030, 1, 1, 15, 0),
                BranchClock.parseToBranchLocal("2030-01-01T10:00:00Z", karachi));
    }

    @Test
    void naiveInputIsTakenAsBranchLocal() {
        Branch dubai = Branch.builder().timezone("Asia/Dubai").build();
        assertEquals(LocalDateTime.of(2030, 1, 1, 10, 0),
                BranchClock.parseToBranchLocal("2030-01-01T10:00:00", dubai));
    }

    @Test
    void invalidZoneFallsBackToDefaultInsteadOfThrowing() {
        Branch bad = Branch.builder().timezone("Not/AZone").build();
        assertEquals(LocalDateTime.of(2030, 1, 1, 10, 0),
                BranchClock.parseToBranchLocal("2030-01-01T10:00:00", bad));
    }
}
