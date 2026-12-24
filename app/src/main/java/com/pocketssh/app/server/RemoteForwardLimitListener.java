package com.pocketssh.app.server;

import org.apache.sshd.common.forward.LocalForwardingEntry;
import org.apache.sshd.common.forward.PortForwardingEventListener;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.util.net.SshdSocketAddress;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** Caps phone-side listeners created by SSH {@code -R} requests. */
final class RemoteForwardLimitListener implements PortForwardingEventListener {
    static final int DEFAULT_MAX_LISTENERS_PER_SESSION = 4;

    private final int maximumPerSession;
    private final ConcurrentHashMap<Session, SessionReservations> reservationsBySession =
            new ConcurrentHashMap<>();

    RemoteForwardLimitListener() {
        this(DEFAULT_MAX_LISTENERS_PER_SESSION);
    }

    RemoteForwardLimitListener(int maximumPerSession) {
        if (maximumPerSession < 1) {
            throw new IllegalArgumentException("maximumPerSession must be positive");
        }
        this.maximumPerSession = maximumPerSession;
    }

    @Override
    public void establishingExplicitTunnel(
            Session session,
            SshdSocketAddress local,
            SshdSocketAddress remote,
            boolean localForwarding) throws IOException {
        if (!localForwarding) {
            return;
        }
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(local, "local");
        SessionReservations sessionReservations = reservationsBySession.computeIfAbsent(
                session, ignored -> new SessionReservations());
        synchronized (sessionReservations) {
            if (sessionReservations.countLive() >= maximumPerSession) {
                throw new IOException(
                        "remote forwarding listener limit reached ("
                                + maximumPerSession + " per SSH session)");
            }
            sessionReservations.values.add(new Reservation(local));
        }
    }

    @Override
    public void establishedExplicitTunnel(
            Session session,
            SshdSocketAddress local,
            SshdSocketAddress remote,
            boolean localForwarding,
            SshdSocketAddress boundAddress,
            Throwable reason) {
        if (!localForwarding || session == null || local == null) {
            return;
        }
        SessionReservations sessionReservations = reservationsBySession.get(session);
        if (sessionReservations == null) {
            return;
        }
        synchronized (sessionReservations) {
            Reservation reservation = sessionReservations.findNewestPending(local);
            if (reservation == null) {
                return;
            }
            reservation.established = true;
            if (reason == null && !reservation.released && boundAddress != null) {
                reservation.combinedBoundAddress =
                        LocalForwardingEntry.resolveCombinedBoundAddress(local, boundAddress);
            } else {
                reservation.released = true;
                sessionReservations.values.remove(reservation);
            }
            removeEmptySession(session, sessionReservations);
        }
    }

    @Override
    public void tornDownExplicitTunnel(
            Session session,
            SshdSocketAddress address,
            boolean localForwarding,
            SshdSocketAddress remoteAddress,
            Throwable reason) {
        if (!localForwarding || session == null) {
            return;
        }
        SessionReservations sessionReservations = reservationsBySession.get(session);
        if (sessionReservations == null) {
            return;
        }
        synchronized (sessionReservations) {
            Reservation reservation = sessionReservations.findActive(address);
            if (reservation == null) {
                // MINA can tear down a just-added listener before reporting establishment
                // failure. Its synchronized forwarder guarantees at most one such pending
                // request for this session at a time.
                reservation = sessionReservations.findPendingForFailureCleanup();
            }
            if (reservation != null) {
                reservation.released = true;
                if (reservation.established) {
                    sessionReservations.values.remove(reservation);
                }
            }
            removeEmptySession(session, sessionReservations);
        }
    }

    void sessionClosed(Session session) {
        if (session != null) {
            reservationsBySession.remove(session);
        }
    }

    int liveReservations(Session session) {
        SessionReservations sessionReservations = reservationsBySession.get(session);
        if (sessionReservations == null) {
            return 0;
        }
        synchronized (sessionReservations) {
            return sessionReservations.countLive();
        }
    }

    private void removeEmptySession(
            Session session, SessionReservations sessionReservations) {
        if (sessionReservations.values.isEmpty()) {
            reservationsBySession.remove(session, sessionReservations);
        }
    }

    private static boolean sameAddress(
            SshdSocketAddress first, SshdSocketAddress second) {
        return first != null
                && second != null
                && first.getPort() == second.getPort()
                && first.getHostName().equalsIgnoreCase(second.getHostName());
    }

    private static final class SessionReservations {
        private final List<Reservation> values = new ArrayList<>();

        private int countLive() {
            int result = 0;
            for (Reservation reservation : values) {
                if (!reservation.released) {
                    result++;
                }
            }
            return result;
        }

        private Reservation findNewestPending(SshdSocketAddress requestedAddress) {
            for (int index = values.size() - 1; index >= 0; index--) {
                Reservation reservation = values.get(index);
                if (!reservation.established
                        && sameAddress(reservation.requestedAddress, requestedAddress)) {
                    return reservation;
                }
            }
            return null;
        }

        private Reservation findActive(SshdSocketAddress combinedBoundAddress) {
            for (Reservation reservation : values) {
                if (reservation.established
                        && !reservation.released
                        && sameAddress(
                                reservation.combinedBoundAddress, combinedBoundAddress)) {
                    return reservation;
                }
            }
            return null;
        }

        private Reservation findPendingForFailureCleanup() {
            for (int index = values.size() - 1; index >= 0; index--) {
                Reservation reservation = values.get(index);
                if (!reservation.established && !reservation.released) {
                    return reservation;
                }
            }
            return null;
        }
    }

    private static final class Reservation {
        private final SshdSocketAddress requestedAddress;
        private SshdSocketAddress combinedBoundAddress;
        private boolean established;
        private boolean released;

        private Reservation(SshdSocketAddress requestedAddress) {
            this.requestedAddress = requestedAddress;
        }
    }
}
