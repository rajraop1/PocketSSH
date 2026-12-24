package com.pocketssh.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.apache.sshd.common.forward.LocalForwardingEntry;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;

public final class RemoteForwardLimitListenerTest {
    @Test
    public void capsPendingAndEstablishedListenersPerSession() throws Exception {
        RemoteForwardLimitListener listener = new RemoteForwardLimitListener(2);
        Session session = fakeSession();
        SshdSocketAddress first = address(22001);
        SshdSocketAddress second = address(22002);

        establish(listener, session, first, first);
        listener.establishingExplicitTunnel(session, second, null, true);
        assertEquals(2, listener.liveReservations(session));
        assertThrows(
                IOException.class,
                () -> listener.establishingExplicitTunnel(
                        session, address(22003), null, true));

        listener.establishedExplicitTunnel(
                session, second, null, true, null, new IOException("bind failed"));
        assertEquals(1, listener.liveReservations(session));
        listener.establishingExplicitTunnel(session, address(22003), null, true);
        assertEquals(2, listener.liveReservations(session));
    }

    @Test
    public void duplicateFailureReleasesActiveAndPendingExactlyOnce() throws Exception {
        RemoteForwardLimitListener listener = new RemoteForwardLimitListener(3);
        Session session = fakeSession();
        SshdSocketAddress duplicate = address(22101);
        SshdSocketAddress survivor = address(22102);

        establish(listener, session, duplicate, duplicate);
        establish(listener, session, survivor, survivor);
        listener.establishingExplicitTunnel(session, duplicate, null, true);
        assertEquals(3, listener.liveReservations(session));

        listener.tornDownExplicitTunnel(session, duplicate, true, null, null);
        assertEquals(2, listener.liveReservations(session));
        listener.establishedExplicitTunnel(
                session, duplicate, null, true, null, new IOException("duplicate"));
        assertEquals(1, listener.liveReservations(session));

        listener.establishingExplicitTunnel(session, address(22103), null, true);
        listener.establishingExplicitTunnel(session, address(22104), null, true);
        assertEquals(3, listener.liveReservations(session));
    }

    @Test
    public void allocatedPortAliasAndFailedTeardownReleaseListener() throws Exception {
        RemoteForwardLimitListener listener = new RemoteForwardLimitListener(1);
        Session session = fakeSession();
        SshdSocketAddress requested = new SshdSocketAddress("localhost", 0);
        SshdSocketAddress bound = new SshdSocketAddress("127.0.0.1", 45123);
        SshdSocketAddress combined =
                LocalForwardingEntry.resolveCombinedBoundAddress(requested, bound);

        establish(listener, session, requested, bound);
        assertEquals(1, listener.liveReservations(session));
        listener.tornDownExplicitTunnel(
                session, combined, true, null, new IOException("unbind failed"));
        assertEquals(0, listener.liveReservations(session));
    }

    @Test
    public void ignoresOtherForwardingAndClearsSessionState() throws Exception {
        RemoteForwardLimitListener listener = new RemoteForwardLimitListener(1);
        Session session = fakeSession();
        listener.establishingExplicitTunnel(session, address(22201), null, false);
        assertEquals(0, listener.liveReservations(session));

        listener.establishingExplicitTunnel(session, address(22201), null, true);
        listener.sessionClosed(session);
        assertEquals(0, listener.liveReservations(session));
    }

    private static void establish(
            RemoteForwardLimitListener listener,
            Session session,
            SshdSocketAddress requested,
            SshdSocketAddress bound) throws Exception {
        listener.establishingExplicitTunnel(session, requested, null, true);
        listener.establishedExplicitTunnel(
                session, requested, null, true, bound, null);
    }

    private static SshdSocketAddress address(int port) {
        return new SshdSocketAddress("localhost", port);
    }

    private static Session fakeSession() {
        return (Session) Proxy.newProxyInstance(
                Session.class.getClassLoader(),
                new Class<?>[] {Session.class},
                (proxy, method, arguments) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        if ("hashCode".equals(method.getName())) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(method.getName())) {
                            return proxy == arguments[0];
                        }
                        if ("toString".equals(method.getName())) {
                            return "fake-session";
                        }
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }
}
