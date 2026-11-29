package dev.dworks.apps.anexplorer.protocol;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * Nearby Connections' BLE socket over an L2CAP channel, as the phone speaks it.
 *
 * <p>Every write on the channel starts with a 4-byte big-endian length. Before any frame, the
 * phone sends requests: 1 asks for the advertisement of a service (by the 3-byte hash of its
 * id), 2 ends those requests, 3 asks for a data connection. Phones that are only looking fetch
 * the advertisement and hang up; a sender then opens a second channel for the data.
 *
 * <p>On the data connection each packet starts with the service's 3-byte hash, followed by a
 * length-prefixed frame, or with 000000 for a socket control frame (introduction,
 * acknowledgement, disconnection). Each data packet is acknowledged. {@link #getInputStream()}
 * and {@link #getOutputStream()} carry the length-prefixed frames {@link Framing} reads and
 * writes, so {@link InboundConnection} runs on top unchanged.
 */
public final class BleL2capSocket {

    private static final int REQUEST_ADVERTISEMENT = 1;
    private static final int REQUEST_ADVERTISEMENT_FINISH = 2;
    private static final int REQUEST_DATA_CONNECTION = 3;
    private static final int RESPONSE_ADVERTISEMENT = 21;
    private static final int RESPONSE_SERVICE_NOT_FOUND = 22;
    private static final int RESPONSE_DATA_CONNECTION_READY = 23;
    private static final int MAX_PACKET = 1 << 24;

    private final DataInputStream rawIn;
    private final OutputStream rawOut;
    private final byte[] serviceHash = BleAdvertisement.serviceIdHash();
    private final InputStream in = new FrameInput();
    private final OutputStream out = new FrameOutput();

    private BleL2capSocket(DataInputStream rawIn, OutputStream rawOut) {
        this.rawIn = rawIn;
        this.rawOut = rawOut;
    }

    /**
     * Answers the phone's requests on a new channel.
     *
     * @param advertisement the full advertisement, for phones that ask for it
     * @return the socket once the phone asks for a data connection, or null if it hung up first
     */
    public static BleL2capSocket accept(InputStream input, OutputStream output, byte[] advertisement)
            throws IOException {
        DataInputStream data = new DataInputStream(input);
        byte[] ourHash = BleAdvertisement.serviceIdHash();
        while (true) {
            byte[] packet;
            try {
                packet = readPacket(data);
            } catch (java.io.EOFException e) {
                return null;
            }
            int request = packet.length > 0 ? packet[0] & 0xff : 0;
            if (request == REQUEST_ADVERTISEMENT) {
                boolean ours = packet.length >= 6
                        && Arrays.equals(Arrays.copyOfRange(packet, 3, 6), ourHash);
                if (!ours) {
                    writePacket(output, new byte[]{RESPONSE_SERVICE_NOT_FOUND});
                    continue;
                }
                byte[] reply = new byte[3 + advertisement.length];
                reply[0] = RESPONSE_ADVERTISEMENT;
                reply[1] = (byte) (advertisement.length >>> 8);
                reply[2] = (byte) advertisement.length;
                System.arraycopy(advertisement, 0, reply, 3, advertisement.length);
                writePacket(output, reply);
            } else if (request == REQUEST_DATA_CONNECTION) {
                writePacket(output, new byte[]{RESPONSE_DATA_CONNECTION_READY});
                return new BleL2capSocket(data, output);
            } else if (packet.length != 0 && request != REQUEST_ADVERTISEMENT_FINISH) {
                // The phone writes an empty packet before it hangs up
                throw new IOException("Unexpected L2CAP request " + request);
            }
        }
    }

    public InputStream getInputStream() {
        return in;
    }

    public OutputStream getOutputStream() {
        return out;
    }

    /**
     * The data packets' contents after the hash, joined: the phone writes a large frame's length
     * and body as two packets, each with the hash. Control packets need no answer.
     */
    private final class PacketStream extends InputStream {
        private byte[] packet = new byte[0];
        private int position;

        private boolean next() throws IOException {
            while (position >= packet.length) {
                try {
                    packet = readPacket(rawIn);
                } catch (java.io.EOFException e) {
                    return false;
                }
                position = packet.length;
                if (packet.length < 3 || (packet[0] == 0 && packet[1] == 0 && packet[2] == 0)) {
                    continue;
                }
                if (packet[0] != serviceHash[0] || packet[1] != serviceHash[1] || packet[2] != serviceHash[2]) {
                    throw new IOException("Unexpected BLE packet prefix " + Arrays.toString(Arrays.copyOf(packet, 3)));
                }
                position = 3;
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            return next() ? packet[position++] & 0xff : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (!next()) {
                return -1;
            }
            int n = Math.min(len, packet.length - position);
            System.arraycopy(packet, position, b, off, n);
            position += n;
            return n;
        }
    }

    /** Hands on the length-prefixed frames, acknowledging each when its length comes in */
    private final class FrameInput extends InputStream {
        private final DataInputStream stream = new DataInputStream(new PacketStream());
        private byte[] buffer = new byte[0];
        private int position;
        /** Bytes of the current frame's body still to come */
        private int remaining;

        /** Reads until there is data; false when the channel ended. */
        private boolean fill() throws IOException {
            while (position >= buffer.length) {
                if (remaining > 0) {
                    byte[] chunk = new byte[Math.min(remaining, 64 * 1024)];
                    int n = stream.read(chunk);
                    if (n < 0) {
                        return false;
                    }
                    buffer = n == chunk.length ? chunk : Arrays.copyOf(chunk, n);
                    remaining -= n;
                    position = 0;
                    continue;
                }
                int length;
                try {
                    length = stream.readInt();
                } catch (java.io.EOFException e) {
                    return false;
                }
                if (length < 0 || length > MAX_PACKET) {
                    throw new IOException("Invalid BLE frame length " + length);
                }
                // Acknowledged on its length, before the body, with the size the phone wrote:
                // the hash and the length too. The phone waits 2 s for any other size.
                sendAcknowledgement(serviceHash.length + 4 + length);
                buffer = new byte[]{(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
                position = 0;
                remaining = length;
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            if (!fill()) {
                return -1;
            }
            return buffer[position++] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (!fill()) {
                return -1;
            }
            int n = Math.min(len, buffer.length - position);
            System.arraycopy(buffer, position, b, off, n);
            position += n;
            return n;
        }
    }

    /** Collects the length-prefixed frames written and sends each, on flush, as one packet. */
    private final class FrameOutput extends OutputStream {
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

        @Override
        public synchronized void write(int b) {
            pending.write(b);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            pending.write(b, off, len);
        }

        @Override
        public synchronized void flush() throws IOException {
            byte[] all = pending.toByteArray();
            int at = 0;
            while (all.length - at >= 4) {
                int length = readInt(all, at);
                if (all.length - at - 4 < length) {
                    break;
                }
                ByteArrayOutputStream packet = new ByteArrayOutputStream(7 + length);
                packet.write(serviceHash, 0, serviceHash.length);
                packet.write(all, at, 4 + length);
                writePacket(rawOut, packet.toByteArray());
                at += 4 + length;
            }
            pending.reset();
            pending.write(all, at, all.length - at);
        }
    }

    /** SocketControlFrame{PACKET_ACKNOWLEDGEMENT, {service hash, received size}} */
    private void sendAcknowledgement(int received) throws IOException {
        ByteArrayOutputStream ack = new ByteArrayOutputStream();
        ack.write(0x0a);
        ack.write(serviceHash.length);
        ack.write(serviceHash, 0, serviceHash.length);
        ack.write(0x10);
        writeVarint(ack, received);
        byte[] inner = ack.toByteArray();
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        packet.write(new byte[3], 0, 3);
        packet.write(0x08);
        packet.write(3);
        packet.write(0x22);
        packet.write(inner.length);
        packet.write(inner, 0, inner.length);
        writePacket(rawOut, packet.toByteArray());
    }

    static byte[] readPacket(DataInputStream data) throws IOException {
        int length = data.readInt();
        if (length < 0 || length > MAX_PACKET) {
            throw new IOException("Invalid L2CAP packet length " + length);
        }
        byte[] packet = new byte[length];
        data.readFully(packet);
        return packet;
    }

    /** Writes the length and the body at once: the phone reads each write as one packet. */
    static void writePacket(OutputStream out, byte[] body) throws IOException {
        byte[] framed = new byte[4 + body.length];
        framed[0] = (byte) (body.length >>> 24);
        framed[1] = (byte) (body.length >>> 16);
        framed[2] = (byte) (body.length >>> 8);
        framed[3] = (byte) body.length;
        System.arraycopy(body, 0, framed, 4, body.length);
        synchronized (out) {
            out.write(framed);
            out.flush();
        }
    }

    private static int readInt(byte[] b, int at) {
        return (b[at] & 0xff) << 24 | (b[at + 1] & 0xff) << 16 | (b[at + 2] & 0xff) << 8 | (b[at + 3] & 0xff);
    }

    private static void writeVarint(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7f) != 0) {
            out.write((value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }
}
