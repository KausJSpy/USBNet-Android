package com.usbnet.client;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public class USBNetVpnService extends VpnService {
    public static volatile boolean isRunning = false;
    private static final byte FRAME_TCP_CONNECT = 1;
    private static final byte FRAME_TCP_DATA    = 2;
    private static final byte FRAME_TCP_CLOSE   = 3;
    private static final byte FRAME_UDP_PACKET  = 4;

    private ParcelFileDescriptor vpnInterface;
    private Socket pcSocket;
    private DataOutputStream pcOut;
    private final Object writeLock = new Object();

    private final ConcurrentHashMap<String, TcpSession> tcpSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, TcpSession> tcpById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, UdpEndpoint> udpEndpoints = new ConcurrentHashMap<>();
    private final AtomicInteger nextConnId = new AtomicInteger(1);

    private static class TcpSession {
        final int connId;
        final byte[] clientIp;
        final int clientPort;
        final byte[] serverIp;
        final int serverPort;
        long clientSeq;
        long serverSeq;
        boolean finSent;

        TcpSession(int connId, byte[] clientIp, int clientPort, byte[] serverIp, int serverPort, long clientSeq) {
            this.connId = connId;
            this.clientIp = clientIp;
            this.clientPort = clientPort;
            this.serverIp = serverIp;
            this.serverPort = serverPort;
            this.clientSeq = clientSeq;
            this.serverSeq = 1000L + (connId * 10000L);
        }
    }

    private static class UdpEndpoint {
        final byte[] clientIp;
        final int clientPort;
        UdpEndpoint(byte[] clientIp, int clientPort) {
            this.clientIp = clientIp;
            this.clientPort = clientPort;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            stopVpn();
            return START_NOT_STICKY;
        }
        if (!isRunning) {
            startForegroundNotification();
            isRunning = true;
            new Thread(new Runnable() {
                @Override
                public void run() { runTunnel(); }
            }, "USBNet-Tunnel").start();
        }
        return START_STICKY;
    }

    private void startForegroundNotification() {
        String channelId = "usbnet_channel";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(channelId, "USBNet Service", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        Notification.Builder builder = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, channelId)
                : new Notification.Builder(this);
        Notification notif = builder
                .setContentTitle("USBNet Active")
                .setContentText("High-speed reverse tethering via USB")
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .build();
        startForeground(1, notif);
    }

    private void runTunnel() {
        try {
            Builder builder = new Builder();
            builder.setSession("USBNet");
            builder.setMtu(1400);
            builder.addAddress("10.0.0.2", 24);
            builder.addRoute("0.0.0.0", 0);
            builder.addAddress("fd00::2", 64);
            builder.addRoute("::", 0);
            builder.addDnsServer("8.8.8.8");
            builder.addDnsServer("1.1.1.1");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false);
            }
            vpnInterface = builder.establish();
            if (vpnInterface == null) { stopVpn(); return; }

            pcSocket = new Socket();
            pcSocket.setTcpNoDelay(true);
            pcSocket.setReceiveBufferSize(262144);
            pcSocket.setSendBufferSize(262144);
            pcSocket.connect(new InetSocketAddress("127.0.0.1", 9876), 5000);
            pcOut = new DataOutputStream(pcSocket.getOutputStream());
            final DataInputStream pcIn = new DataInputStream(pcSocket.getInputStream());
            final FileInputStream tunIn = new FileInputStream(vpnInterface.getFileDescriptor());
            final FileOutputStream tunOut = new FileOutputStream(vpnInterface.getFileDescriptor());

            new Thread(new Runnable() {
                @Override
                public void run() { readFromPcLoop(pcIn, tunOut); }
            }, "USBNet-Down").start();

            byte[] packet = new byte[32767];
            while (isRunning) {
                int len = tunIn.read(packet);
                if (len > 0) handleOutgoingIpPacket(packet, len, tunOut);
            }
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            stopVpn();
        }
    }

    private void sendFrameToPc(byte type, byte[] payload) throws IOException {
        synchronized (writeLock) {
            if (pcOut == null) return;
            pcOut.writeByte(type);
            pcOut.writeInt(payload.length);
            if (payload.length > 0) pcOut.write(payload);
            pcOut.flush();
        }
    }

    private void handleOutgoingIpPacket(byte[] pkt, int len, FileOutputStream tunOut) {
        if (len < 20) return;
        int version = (pkt[0] >> 4) & 0xF;
        if (version != 4) return;
        int ihl = (pkt[0] & 0xF) * 4;
        if (len < ihl) return;
        int protocol = pkt[9] & 0xFF;
        byte[] srcIp = new byte[]{pkt[12], pkt[13], pkt[14], pkt[15]};
        byte[] dstIp = new byte[]{pkt[16], pkt[17], pkt[18], pkt[19]};
        if (protocol == 6 && len >= ihl + 20) {
            handleOutgoingTcp(pkt, ihl, len, srcIp, dstIp, tunOut);
        } else if (protocol == 17 && len >= ihl + 8) {
            handleOutgoingUdp(pkt, ihl, len, srcIp, dstIp);
        }
    }

    private void handleOutgoingTcp(byte[] pkt, int ihl, int totalLen, byte[] srcIp, byte[] dstIp, FileOutputStream tunOut) {
        int srcPort = ((pkt[ihl] & 0xFF) << 8) | (pkt[ihl + 1] & 0xFF);
        int dstPort = ((pkt[ihl + 2] & 0xFF) << 8) | (pkt[ihl + 3] & 0xFF);
        long seq = ((pkt[ihl + 4] & 0xFFL) << 24) | ((pkt[ihl + 5] & 0xFFL) << 16) | ((pkt[ihl + 6] & 0xFFL) << 8) | (pkt[ihl + 7] & 0xFFL);
        int tcpHeaderLen = ((pkt[ihl + 12] >> 4) & 0xF) * 4;
        int flags = pkt[ihl + 13] & 0xFF;
        boolean syn = (flags & 0x02) != 0;
        boolean ack = (flags & 0x10) != 0;
        boolean fin = (flags & 0x01) != 0;
        boolean rst = (flags & 0x04) != 0;
        int dataOffset = ihl + tcpHeaderLen;
        int dataLen = Math.max(0, totalLen - dataOffset);
        String key = srcPort + "->" + (dstIp[0] & 0xFF) + "." + (dstIp[1] & 0xFF) + "." + (dstIp[2] & 0xFF) + "." + (dstIp[3] & 0xFF) + ":" + dstPort;

        try {
            if (syn && !ack) {
                int connId = nextConnId.getAndIncrement();
                TcpSession session = new TcpSession(connId, srcIp, srcPort, dstIp, dstPort, seq + 1);
                tcpSessions.put(key, session);
                tcpById.put(connId, session);
                ByteBuffer buf = ByteBuffer.allocate(10);
                buf.putInt(connId);
                buf.put(dstIp);
                buf.putShort((short) dstPort);
                sendFrameToPc(FRAME_TCP_CONNECT, buf.array());
                writeSynAckToTun(tunOut, session);
                session.serverSeq += 1;
                return;
            }
            TcpSession session = tcpSessions.get(key);
            if (session == null) return;
            if (rst) {
                tcpSessions.remove(key);
                tcpById.remove(session.connId);
                ByteBuffer buf = ByteBuffer.allocate(4);
                buf.putInt(session.connId);
                sendFrameToPc(FRAME_TCP_CLOSE, buf.array());
                return;
            }
            if (dataLen > 0) {
                session.clientSeq = seq + dataLen;
                ByteBuffer buf = ByteBuffer.allocate(4 + dataLen);
                buf.putInt(session.connId);
                buf.put(pkt, dataOffset, dataLen);
                sendFrameToPc(FRAME_TCP_DATA, buf.array());
                writeTcpPacketToTun(tunOut, session, 0x10, new byte[0]);
            }
            if (fin) {
                session.clientSeq += 1;
                writeTcpPacketToTun(tunOut, session, 0x11, new byte[0]);
                session.serverSeq += 1;
                tcpSessions.remove(key);
                tcpById.remove(session.connId);
                ByteBuffer buf = ByteBuffer.allocate(4);
                buf.putInt(session.connId);
                sendFrameToPc(FRAME_TCP_CLOSE, buf.array());
            }
        } catch (Exception ignored) {}
    }
	private void handleOutgoingUdp(byte[] pkt, int ihl, int totalLen, byte[] srcIp, byte[] dstIp) {
int srcPort = ((pkt[ihl] & 0xFF) << 8) | (pkt[ihl + 1] & 0xFF);
int dstPort = ((pkt[ihl + 2] & 0xFF) << 8) | (pkt[ihl + 3] & 0xFF);
int udpPayloadOffset = ihl + 8;
int udpPayloadLen = totalLen - udpPayloadOffset;
if (udpPayloadLen <= 0) return;
udpEndpoints.put(srcPort, new UdpEndpoint(srcIp, srcPort));
try {
ByteBuffer buf = ByteBuffer.allocate(10 + udpPayloadLen);
buf.putInt(srcPort);
buf.put(dstIp);
buf.putShort((short) dstPort);
buf.put(pkt, udpPayloadOffset, udpPayloadLen);
sendFrameToPc(FRAME_UDP_PACKET, buf.array());
} catch (Exception ignored) {}
}
private void readFromPcLoop(DataInputStream pcIn, FileOutputStream tunOut) {
try {
while (isRunning) {
byte type = pcIn.readByte();
int len = pcIn.readInt();
if (len < 0 || len > 131072) break;
byte[] payload = new byte[len];
pcIn.readFully(payload);
if (type == FRAME_TCP_DATA && len > 4) {
ByteBuffer bb = ByteBuffer.wrap(payload);
int connId = bb.getInt();
TcpSession session = tcpById.get(connId);
if (session != null) {
byte[] data = new byte[len - 4];
bb.get(data);
int offset = 0;
while (offset < data.length) {
int chunk = Math.min(1340, data.length - offset);
byte[] slice = new byte[chunk];
System.arraycopy(data, offset, slice, 0, chunk);
writeTcpPacketToTun(tunOut, session, 0x18, slice);
session.serverSeq += chunk;
offset += chunk;
}
}
} else if (type == FRAME_TCP_CLOSE && len >= 4) {
int connId = ByteBuffer.wrap(payload).getInt();
TcpSession session = tcpById.remove(connId);
if (session != null && !session.finSent) {
session.finSent = true;
writeTcpPacketToTun(tunOut, session, 0x11, new byte[0]);
session.serverSeq += 1;
}
} else if (type == FRAME_UDP_PACKET && len > 10) {
ByteBuffer bb = ByteBuffer.wrap(payload);
int clientPort = bb.getInt();
byte[] remoteIp = new byte[4];
bb.get(remoteIp);
int remotePort = bb.getShort() & 0xFFFF;
byte[] udpData = new byte[len - 10];
bb.get(udpData);
UdpEndpoint ep = udpEndpoints.get(clientPort);
if (ep != null) {
writeUdpPacketToTun(tunOut, remoteIp, remotePort, ep.clientIp, ep.clientPort, udpData);
}
}
}
} catch (Exception ignored) {
} finally {
stopVpn();
}
}
private void writeSynAckToTun(FileOutputStream tunOut, TcpSession s) {
int ipLen = 20 + 28;
byte[] pkt = new byte[ipLen];
pkt[0] = 0x45;
pkt[2] = (byte) (ipLen >> 8);
pkt[3] = (byte) ipLen;
pkt[8] = 64;
pkt[9] = 6;
System.arraycopy(s.serverIp, 0, pkt, 12, 4);
System.arraycopy(s.clientIp, 0, pkt, 16, 4);
writeChecksum(pkt, 0, 20, 10);
int t = 20;
pkt[t] = (byte) (s.serverPort >> 8);
pkt[t + 1] = (byte) s.serverPort;
pkt[t + 2] = (byte) (s.clientPort >> 8);
pkt[t + 3] = (byte) s.clientPort;
putInt(pkt, t + 4, (int) s.serverSeq);
putInt(pkt, t + 8, (int) s.clientSeq);
pkt[t + 12] = 0x70; // 28-byte TCP header (20 + 8 bytes options)
pkt[t + 13] = 0x12; // SYN+ACK
pkt[t + 14] = (byte) 0xFF;
pkt[t + 15] = (byte) 0xFF;
// Option 1: MSS = 1360 (0x0550)
pkt[t + 20] = 0x02; pkt[t + 21] = 0x04; pkt[t + 22] = 0x05; pkt[t + 23] = 0x50;
// Option 2: NOP + Window Scale = 7 (8MB window)
pkt[t + 24] = 0x01; pkt[t + 25] = 0x03; pkt[t + 26] = 0x03; pkt[t + 27] = 0x07;
writeTransportChecksum(pkt, 20, 28, 6, t + 16);
synchronized (tunOut) {
try { tunOut.write(pkt); } catch (IOException ignored) {}
}
}
private void writeTcpPacketToTun(FileOutputStream tunOut, TcpSession s, int flags, byte[] data) {
int ipLen = 20 + 20 + data.length;
byte[] pkt = new byte[ipLen];
pkt[0] = 0x45;
pkt[2] = (byte) (ipLen >> 8);
pkt[3] = (byte) ipLen;
pkt[8] = 64;
pkt[9] = 6;
System.arraycopy(s.serverIp, 0, pkt, 12, 4);
System.arraycopy(s.clientIp, 0, pkt, 16, 4);
writeChecksum(pkt, 0, 20, 10);
int t = 20;
pkt[t] = (byte) (s.serverPort >> 8);
pkt[t + 1] = (byte) s.serverPort;
pkt[t + 2] = (byte) (s.clientPort >> 8);
pkt[t + 3] = (byte) s.clientPort;
putInt(pkt, t + 4, (int) s.serverSeq);
putInt(pkt, t + 8, (int) s.clientSeq);
pkt[t + 12] = 0x50;
pkt[t + 13] = (byte) flags;
pkt[t + 14] = (byte) 0xFF;
pkt[t + 15] = (byte) 0xFF;
System.arraycopy(data, 0, pkt, 40, data.length);
writeTransportChecksum(pkt, 20, 20 + data.length, 6, t + 16);
synchronized (tunOut) {
try { tunOut.write(pkt); } catch (IOException ignored) {}
}
}
private void writeUdpPacketToTun(FileOutputStream tunOut, byte[] srcIp, int srcPort, byte[] dstIp, int dstPort, byte[] data) {
int udpLen = 8 + data.length;
int ipLen = 20 + udpLen;
byte[] pkt = new byte[ipLen];
pkt[0] = 0x45;
pkt[2] = (byte) (ipLen >> 8);
pkt[3] = (byte) ipLen;
pkt[8] = 64;
pkt[9] = 17;
System.arraycopy(srcIp, 0, pkt, 12, 4);
System.arraycopy(dstIp, 0, pkt, 16, 4);
writeChecksum(pkt, 0, 20, 10);
int u = 20;
pkt[u] = (byte) (srcPort >> 8);
pkt[u + 1] = (byte) srcPort;
pkt[u + 2] = (byte) (dstPort >> 8);
pkt[u + 3] = (byte) dstPort;
pkt[u + 4] = (byte) (udpLen >> 8);
pkt[u + 5] = (byte) udpLen;
System.arraycopy(data, 0, pkt, 28, data.length);
writeTransportChecksum(pkt, 20, udpLen, 17, u + 6);
synchronized (tunOut) {
try { tunOut.write(pkt); } catch (IOException ignored) {}
}
}
private static void putInt(byte[] b, int off, int v) {
b[off] = (byte) (v >> 24);
b[off + 1] = (byte) (v >> 16);
b[off + 2] = (byte) (v >> 8);
b[off + 3] = (byte) v;
}
private static void writeChecksum(byte[] buf, int start, int len, int csumOffset) {
long sum = 0;
for (int i = start; i < start + len; i += 2) {
int word = ((buf[i] & 0xFF) << 8) + (i + 1 < start + len ? (buf[i + 1] & 0xFF) : 0);
sum += word;
}
while ((sum >> 16) != 0) sum = (sum & 0xFFFF) + (sum >> 16);
int csum = (int) ~sum;
buf[csumOffset] = (byte) (csum >> 8);
buf[csumOffset + 1] = (byte) csum;
}
private static void writeTransportChecksum(byte[] pkt, int start, int len, int proto, int csumOffset) {
long sum = 0;
for (int i = 12; i < 20; i += 2) {
sum += ((pkt[i] & 0xFF) << 8) + (pkt[i + 1] & 0xFF);
}
sum += proto;
sum += len;
for (int i = start; i < start + len; i += 2) {
int word = ((pkt[i] & 0xFF) << 8) + (i + 1 < start + len ? (pkt[i + 1] & 0xFF) : 0);
sum += word;
}
while ((sum >> 16) != 0) sum = (sum & 0xFFFF) + (sum >> 16);
int csum = (int) ~sum;
if (proto == 17 && csum == 0) csum = 0xFFFF;
pkt[csumOffset] = (byte) (csum >> 8);
pkt[csumOffset + 1] = (byte) csum;
}
private void stopVpn() {
isRunning = false;
try { if (pcSocket != null) pcSocket.close(); } catch (Exception ignored) {}
try { if (vpnInterface != null) vpnInterface.close(); } catch (Exception ignored) {}
tcpSessions.clear();
tcpById.clear();
udpEndpoints.clear();
stopForeground(true);
stopSelf();
}
@Override
public void onDestroy() {
stopVpn();
super.onDestroy();
}
}
