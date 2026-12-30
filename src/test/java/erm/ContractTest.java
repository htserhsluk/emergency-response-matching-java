package erm;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ContractTest {
 @Test void routing() {
    assertEquals(0,Util.shard("a85436856b77bedb7342aa69cbcd419d"));
    assertEquals(32,Util.id("create-request","example-request-key").length());
    assertNotEquals(Util.id("create-request","example-request-key"),Util.id("register-resource","example-request-key"));
 }
 @Test void coordinatesAndKeys(){
    assertThrows(IllegalArgumentException.class,()->Util.key("short"));
    assertThrows(IllegalArgumentException.class,()->Util.key("0123456789012345\n"));
    var location=Util.json("{\"latitude\":0,\"longitude\":180}");
    assertEquals(0,Util.distance(location,location));
    assertEquals(0,Util.distance(location,location.deepCopy().put("longitude",-180)),1e-7);
    var body=Util.json("{\"type\":\"WATER\",\"availability\":false}");
    assertThrows(IllegalArgumentException.class,()->Commands.validate(body,false));
    body.set("location",location);
    Commands.validate(body,false);
    location.put("latitude",91);
    assertThrows(IllegalArgumentException.class,()->Commands.validate(body,false));
 }
}
