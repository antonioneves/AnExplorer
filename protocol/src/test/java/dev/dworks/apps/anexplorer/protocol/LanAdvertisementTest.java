package dev.dworks.apps.anexplorer.protocol;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.util.Base64;

import org.junit.Test;

public class LanAdvertisementTest {

    @Test
    public void serviceNameCarriesTheEndpointIdAndServiceHash() {
        byte[] name = Base64.getUrlDecoder().decode(LanAdvertisement.serviceName("7DO4"));
        assertArrayEquals(new byte[] {0x23, '7', 'D', 'O', '4', (byte) 0xfc, (byte) 0x9f, 0x5e, 0, 0}, name);
    }

    @Test
    public void endpointInfoRecordRoundTrips() {
        byte[] info = EndpointInfo.serialize("Living Room TV", EndpointInfo.DeviceType.LAPTOP);
        byte[] decoded = Base64.getUrlDecoder().decode(LanAdvertisement.endpointInfoRecord(info));
        assertEquals("Living Room TV", EndpointInfo.parse(decoded).getDeviceName());
    }
}
