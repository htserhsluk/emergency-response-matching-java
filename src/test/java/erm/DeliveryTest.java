package erm;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DeliveryTest {
    @Test void rejectsUnknownOrMalformedPayloadsBeforeProcessing() throws Exception {
        for(String raw:new String[]{"null","not-json","{}",
            "{\"requestId\":\"bad\",\"generation\":1}",
            "{\"requestId\":\"00000000000000000000000000000000\",\"generation\":0}",
            "{\"requestId\":\"00000000000000000000000000000000\",\"generation\":1,\"unknown\":1}"}){
            assertNull(Worker.parse(raw.getBytes(StandardCharsets.UTF_8)));
        }
        var expected=new Events.Job(Util.id("create-request","test-delivery-identity"),1);
        assertEquals(expected,Worker.parse(Util.MAPPER.writeValueAsBytes(expected)));
    }
}
