package erm;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.ByteBuffer;
import java.security.*;
import java.util.HexFormat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.lang.Math.*;

final class Util {
    static final ObjectMapper MAPPER = new ObjectMapper()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    static ObjectNode json(String s) {
        try {
            if (MAPPER.readTree(s) instanceof ObjectNode obj) return obj;
        } catch (java.io.IOException ignored) {}
        throw new IllegalArgumentException("Expected a JSON object");
    }
    static void key(String s) {
        if (s == null || !s.matches("[ -~]{16,128}")) throw new IllegalArgumentException("Invalid Idempotency-Key");
    }
    static byte[] hash(String input) {
        try { return MessageDigest.getInstance("SHA-256").digest(input.getBytes(UTF_8)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    static String id(String kind,String key){
        return HexFormat.of().formatHex(hash("erm:v1\0"+kind+"\0"+key),0,16);
    }
    static int shard(String id) {
        if (id==null || !id.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("Invalid ID");
        return (int)Long.remainderUnsigned(ByteBuffer.wrap(hash(id)).getLong(),3);
    }
    static double distance(JsonNode a,JsonNode b){
        double x=toRadians(a.path("latitude").asDouble()), y=toRadians(b.path("latitude").asDouble());
        double delta=toRadians(IEEEremainder(a.path("longitude").asDouble()-b.path("longitude").asDouble(),360));
        if(x==y && abs(x)==PI/2) return 0;
        double h=pow(sin((x-y)/2),2)+cos(x)*cos(y)*pow(sin(delta/2),2);
        return 12742000*asin(sqrt(min(1,h)));
    }
}
