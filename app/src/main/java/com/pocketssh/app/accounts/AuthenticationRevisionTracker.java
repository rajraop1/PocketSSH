package com.pocketssh.app.accounts;

/** Issues and invalidates short-lived proofs used between SSH authentication callbacks. */
final class AuthenticationRevisionTracker {
    private long revision;

    synchronized UserStore.AuthenticationTicket issue(String username) {
        return new UserStore.AuthenticationTicket(username, revision);
    }

    synchronized boolean isCurrent(
            UserStore.AuthenticationTicket ticket, String expectedUsername) {
        return ticket != null
                && expectedUsername.equals(ticket.username())
                && revision == ticket.revision();
    }

    synchronized void invalidate() {
        revision++;
    }
}
