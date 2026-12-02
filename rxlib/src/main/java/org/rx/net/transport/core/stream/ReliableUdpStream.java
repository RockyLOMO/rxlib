package org.rx.net.transport.core.stream;

import io.netty.buffer.ByteBuf;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;

import java.net.InetSocketAddress;

/**
 * High-level facade over {@link TransportPathManager} providing UDP-first reliable byte streaming
 * plus independent unreliable native UDP datagrams.
 */
public final class ReliableUdpStream implements AutoCloseable {
    private final TransportPathManager pathManager;

    public ReliableUdpStream(TransportPathManager pathManager) {
        if (pathManager == null) {
            throw new NullPointerException("pathManager");
        }
        this.pathManager = pathManager;
    }

    public TransportPathManager pathManager() {
        return pathManager;
    }

    public PathState state() {
        return pathManager.state();
    }

    public int epoch() {
        return pathManager.activeEpoch();
    }

    public UdpCarrierMode carrierMode() {
        return pathManager.carrierMode();
    }

    public boolean isWritable() {
        return pathManager.isWritable();
    }

    public int write(ByteBuf data) {
        return pathManager.writeStream(data);
    }

    public void shutdownOutput() {
        pathManager.shutdownStreamOutput();
    }

    public void reset(int reasonCode) {
        pathManager.resetStream(reasonCode);
    }

    public boolean sendDatagram(ByteBuf datagram) {
        return pathManager.sendNativeDatagram(datagram);
    }

    public boolean sendDatagram(ByteBuf datagram, int ttlMillis) {
        return pathManager.sendNativeDatagram(datagram, ttlMillis);
    }

    public boolean onUdpPacket(ByteBuf packet, InetSocketAddress sender) {
        return pathManager.onUdpPacket(packet, sender);
    }

    public boolean onTcpFrame(ByteBuf frame) {
        return pathManager.onTcpFrame(frame);
    }

    public void tick(long nowMillis) {
        pathManager.tick(nowMillis);
    }

    public long nextDelayMillis(long nowMillis) {
        return pathManager.nextDelayMillis(nowMillis);
    }

    @Override
    public void close() {
        pathManager.close();
    }
}
