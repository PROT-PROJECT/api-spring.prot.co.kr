package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class ConsentVersionsTest {

    @Test
    void perDocumentVersions() {
        for (String d : new String[] {"USER_TERMS", "TRAINER_TERMS", "TRAINER_PROFILE", "MARKETING", "LOCATION_TERMS"}) {
            assertEquals("2027-01-06", ConsentVersions.of(d));
        }
        assertEquals("2027-01-06", ConsentVersions.of("TRAINER_GENDER"));
        assertEquals("2027-01-06", ConsentVersions.of("CENTER_THIRD_PARTY"));
        assertEquals("2027-01-06", ConsentVersions.of("PT_CANCEL_RULE"));
        assertEquals("2027-01-06", ConsentVersions.of("PT_HEALTH"));
        assertThrows(IllegalArgumentException.class, () -> ConsentVersions.of("TYPO"));
    }
}
