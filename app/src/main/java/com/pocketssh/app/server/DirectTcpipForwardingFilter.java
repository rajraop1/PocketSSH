package com.pocketssh.app.server;

import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.apache.sshd.server.forward.ForwardingFilter;
import org.apache.sshd.server.forward.TcpForwardingFilter;

/** Allows outbound TCP forwarding and loopback-only server listeners. */
final class DirectTcpipForwardingFilter implements ForwardingFilter {
    static final DirectTcpipForwardingFilter INSTANCE = new DirectTcpipForwardingFilter();

    private DirectTcpipForwardingFilter() {
    }

    @Override
    public boolean canForwardAgent(Session session, String requestType) {
        return false;
    }

    @Override
    public boolean canForwardX11(Session session, String requestType) {
        return false;
    }

    @Override
    public boolean canListen(SshdSocketAddress address, Session session) {
        return address != null && SshdSocketAddress.isLoopback(address.getHostName());
    }

    @Override
    public boolean canConnect(
            TcpForwardingFilter.Type type,
            SshdSocketAddress address,
            Session session) {
        return type == TcpForwardingFilter.Type.Direct;
    }
}
