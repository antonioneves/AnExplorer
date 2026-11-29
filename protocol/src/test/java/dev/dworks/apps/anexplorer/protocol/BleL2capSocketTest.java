package dev.dworks.apps.anexplorer.protocol;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

public class BleL2capSocketTest {

    private static final byte[] HASH = {(byte) 0xfc, (byte) 0x9f, 0x5e};

    @Test
    public void serviceHashIsQuickShares() {
        assertArrayEquals(HASH, BleAdvertisement.serviceIdHash());
    }

    @Test
    public void headerCarriesTheAdvertisementHashAndPsm() {
        byte[] info = EndpointInfo.serialize("Living Room TV", EndpointInfo.DeviceType.LAPTOP);
        BleAdvertisement advertisement = new BleAdvertisement(info, 0x0085, "AB12");
        byte[] header = advertisement.getHeader();
        String text = new String(header, StandardCharsets.US_ASCII);
        // Web-safe and unpadded, or Nearby misreads the hash and the PSM
        assertEquals(-1, text.indexOf('+'));
        assertEquals(-1, text.indexOf('/'));
        assertEquals(-1, text.indexOf('='));
        byte[] raw = Base64.getUrlDecoder().decode(text);
        assertEquals(17, raw.length);
        assertEquals((2 << 5) | 1, raw[0] & 0xff);
        assertEquals(0x00, raw[15]);
        assertEquals((byte) 0x85, raw[16]);

        byte[] slot = advertisement.getSlot();
        assertArrayEquals(HASH, Arrays.copyOfRange(slot, 1, 4));
        assertArrayEquals(new byte[]{0x01, 0x00, (byte) 0x85}, Arrays.copyOfRange(slot, slot.length - 3, slot.length));
    }

    @Test
    public void bloomFilterHoldsTheServiceId() {
        byte[] bits = new byte[10];
        BleAdvertisement.addToBloomFilter(bits, BleAdvertisement.SERVICE_ID.getBytes(StandardCharsets.UTF_8));
        int set = 0;
        for (byte b : bits) {
            set += Integer.bitCount(b & 0xff);
        }
        // Five hashes, which may land on the same bit
        assertEquals(true, set >= 1 && set <= 5);
    }

    @Test
    public void lookingPhoneGetsTheAdvertisementAndHangsUp() throws IOException {
        byte[] slot = {1, 2, 3, 4};
        ByteArrayOutputStream phone = new ByteArrayOutputStream();
        packet(phone, new byte[]{1, 0, 3, HASH[0], HASH[1], HASH[2]});
        packet(phone, new byte[]{1, 0, 3, 9, 9, 9});
        packet(phone, new byte[]{2});
        packet(phone, new byte[0]);
        ByteArrayOutputStream tv = new ByteArrayOutputStream();

        assertNull(BleL2capSocket.accept(new ByteArrayInputStream(phone.toByteArray()), tv, slot));

        DataInputStream replies = new DataInputStream(new ByteArrayInputStream(tv.toByteArray()));
        assertArrayEquals(new byte[]{21, 0, 4, 1, 2, 3, 4}, BleL2capSocket.readPacket(replies));
        assertArrayEquals(new byte[]{22}, BleL2capSocket.readPacket(replies));
    }

    @Test
    public void framesPassThroughAndAreAcknowledged() throws IOException {
        ByteArrayOutputStream phone = new ByteArrayOutputStream();
        packet(phone, new byte[]{3});
        // An introduction, then a data packet with its own length
        packet(phone, new byte[]{0, 0, 0, 0x08, 0x01, 0x12, 0x02, 0x0a, 0x00});
        packet(phone, new byte[]{HASH[0], HASH[1], HASH[2], 0, 0, 0, 2, 7, 8});
        ByteArrayOutputStream tv = new ByteArrayOutputStream();

        BleL2capSocket socket = BleL2capSocket.accept(new ByteArrayInputStream(phone.toByteArray()), tv, new byte[0]);
        assertNotNull(socket);
        byte[] frame = Framing.readFrame(socket.getInputStream());
        assertArrayEquals(new byte[]{7, 8}, frame);

        socket.getOutputStream().write(new byte[]{0, 0, 0, 1, 5});
        socket.getOutputStream().flush();

        DataInputStream replies = new DataInputStream(new ByteArrayInputStream(tv.toByteArray()));
        assertArrayEquals(new byte[]{23}, BleL2capSocket.readPacket(replies));
        byte[] ack = BleL2capSocket.readPacket(replies);
        assertArrayEquals(new byte[]{0, 0, 0, 0x08, 3, 0x22, 7, 0x0a, 3, HASH[0], HASH[1], HASH[2], 0x10, 9}, ack);
        assertArrayEquals(new byte[]{HASH[0], HASH[1], HASH[2], 0, 0, 0, 1, 5}, BleL2capSocket.readPacket(replies));
    }

    @Test
    public void framesSplitAcrossPacketsAreJoined() throws IOException {
        ByteArrayOutputStream phone = new ByteArrayOutputStream();
        packet(phone, new byte[]{3});
        // A large frame's length and body come as two packets, each with the hash, as the
        // phone sends them; an acknowledgement comes in between
        packet(phone, new byte[]{HASH[0], HASH[1], HASH[2], 0, 0, 0, 5});
        packet(phone, new byte[]{0, 0, 0, 0x08, 3, 0x22, 1, 0x10});
        packet(phone, new byte[]{HASH[0], HASH[1], HASH[2], 1, 2, 3, 4, 5});
        packet(phone, new byte[]{HASH[0], HASH[1], HASH[2], 0, 0, 0, 1, 9});
        ByteArrayOutputStream tv = new ByteArrayOutputStream();

        BleL2capSocket socket = BleL2capSocket.accept(new ByteArrayInputStream(phone.toByteArray()), tv, new byte[0]);
        assertNotNull(socket);
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, Framing.readFrame(socket.getInputStream()));
        assertArrayEquals(new byte[]{9}, Framing.readFrame(socket.getInputStream()));

        DataInputStream replies = new DataInputStream(new ByteArrayInputStream(tv.toByteArray()));
        assertArrayEquals(new byte[]{23}, BleL2capSocket.readPacket(replies));
        assertEquals(12, BleL2capSocket.readPacket(replies)[13]);
        assertEquals(8, BleL2capSocket.readPacket(replies)[13]);
    }

    private static void packet(ByteArrayOutputStream out, byte[] body) throws IOException {
        BleL2capSocket.writePacket(out, body);
    }
}
