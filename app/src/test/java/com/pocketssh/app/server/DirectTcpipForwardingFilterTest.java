package com.pocketssh.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.apache.sshd.server.forward.TcpForwardingFilter;
import org.junit.Test;

public final class DirectTcpipForwardingFilterTest {
    private final DirectTcpipForwardingFilter filter = DirectTcpipForwardingFilter.INSTANCE;

    @Test
    public void outboundDirectChannelsSupportLocalAndDynamicForwarding() {
        assertTrue(filter.canConnect(
                TcpForwardingFilter.Type.Direct,
                new SshdSocketAddress("example.com", 443),
                null));
        assertFalse(filter.canConnect(
                TcpForwardingFilter.Type.Forwarded,
                new SshdSocketAddress("example.com", 443),
                null));
    }

    @Test
    public void remoteForwardingCanListenOnlyOnLoopback() {
        assertTrue(filter.canListen(new SshdSocketAddress("localhost", 8080), null));
        assertTrue(filter.canListen(new SshdSocketAddress("127.0.0.1", 8080), null));
        assertTrue(filter.canListen(new SshdSocketAddress("::1", 8080), null));
        assertFalse(filter.canListen(new SshdSocketAddress("0.0.0.0", 8080), null));
        assertFalse(filter.canListen(new SshdSocketAddress("192.168.1.20", 8080), null));
    }

    @Test
    public void agentAndX11ForwardingStayDisabled() {
        assertFalse(filter.canForwardAgent(null, "auth-agent-req@openssh.com"));
        assertFalse(filter.canForwardX11(null, "x11-req"));
    }
}
