package com.pocketssh.app.accounts;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class AuthenticationRevisionTrackerTest {
    @Test
    public void mutationInvalidatesPreviouslyIssuedTicket() {
        AuthenticationRevisionTracker tracker = new AuthenticationRevisionTracker();
        UserStore.AuthenticationTicket ticket = tracker.issue("jumbojet");

        assertTrue(tracker.isCurrent(ticket, "jumbojet"));
        tracker.invalidate();
        assertFalse(tracker.isCurrent(ticket, "jumbojet"));
        assertTrue(tracker.isCurrent(tracker.issue("jumbojet"), "jumbojet"));
    }

    @Test
    public void ticketCannotAuthorizeAnotherUsername() {
        AuthenticationRevisionTracker tracker = new AuthenticationRevisionTracker();
        UserStore.AuthenticationTicket ticket = tracker.issue("jumbojet");

        assertFalse(tracker.isCurrent(ticket, "another_user"));
        assertFalse(tracker.isCurrent(null, "jumbojet"));
    }
}
