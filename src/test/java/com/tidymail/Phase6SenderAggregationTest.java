package com.tidymail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import com.tidymail.util.Rfc5322Util;
import org.junit.jupiter.api.Test;

/** Shared sender parsing used by the current metadata and grouping paths. */
class Phase6SenderAggregationTest {
    @Test
    void T6_a_01_extractAddrSpecHappyPaths() {
        assertEquals("john@example.com",
            Rfc5322Util.extractAddrSpec("John Doe <JoHn@Example.COM>"));
        assertEquals("jane@doe.org",
            Rfc5322Util.extractAddrSpec("jane(comment)@doe.org"));
    }

    @Test
    void T6_a_02_extractAddrSpecGuards() {
        assertNull(Rfc5322Util.extractAddrSpec(null));
        assertNull(Rfc5322Util.extractAddrSpec(""));
        assertNull(Rfc5322Util.extractAddrSpec("@nodomainprefix.com"));
        assertNull(Rfc5322Util.extractAddrSpec("noatsign.com"));
        assertNull(Rfc5322Util.extractAddrSpec("user@"));
    }

    @Test
    void T6_a_03_extractDomainHappyPaths() {
        assertEquals("example.com",
            Rfc5322Util.extractDomain("John <john@Example.COM>"));
        assertEquals("doe.org",
            Rfc5322Util.extractDomain("jane@doe.org"));
    }

    @Test
    void T6_a_04_extractDomainGuards() {
        assertNull(Rfc5322Util.extractDomain(null));
        assertNull(Rfc5322Util.extractDomain("@prefixempty.com"));
        assertNull(Rfc5322Util.extractDomain("noat"));
        assertNull(Rfc5322Util.extractDomain("trailing@"));
        assertNull(Rfc5322Util.extractDomain("<john@example.com"));
    }
}
