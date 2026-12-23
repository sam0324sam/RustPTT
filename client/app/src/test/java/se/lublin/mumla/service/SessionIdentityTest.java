package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class SessionIdentityTest {

    @Test
    public void prefersTheServerGivenName() {
        assertEquals("alice", SessionIdentity.resolve(" alice ", "bob", "carol"));
    }

    @Test
    public void fallsBackToTargetThenDefault() {
        assertEquals("bob", SessionIdentity.resolve(null, " bob", "carol"));
        assertEquals("carol", SessionIdentity.resolve("  ", "", "carol "));
    }

    @Test
    public void userWhenNothingIsKnown() {
        assertEquals(SessionIdentity.FALLBACK_NAME, SessionIdentity.resolve(null, null, " "));
        assertEquals("User", SessionIdentity.FALLBACK_NAME);
    }
}
