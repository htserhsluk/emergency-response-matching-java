package erm;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

@Component
class Remote {
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String base=System.getenv("ERM_COORDINATOR_URL");
    final String secret=java.util.Objects.requireNonNull(System.getenv("ERM_INTERNAL_SECRET"));
    HttpResponse<byte[]> call(String path,String method,String key,byte[] bytes){
        try{
            var builder=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofMillis(6800))
                .header("X-Internal-Secret",secret).header("Content-Type","application/json");
            if(key!=null) builder.header("Idempotency-Key",key);
            return http.send(builder.method(method,bytes==null?HttpRequest.BodyPublishers.noBody():
                HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),HttpResponse.BodyHandlers.ofByteArray());
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new ResponseStatusException(SERVICE_UNAVAILABLE);}
        catch(java.io.IOException e){throw new ResponseStatusException(SERVICE_UNAVAILABLE);}
    }
    void post(String path,Object value){
        try{
            if(call(path,"POST",null,Util.MAPPER.writeValueAsBytes(value)).statusCode()/100!=2)
                throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        }catch(java.io.IOException e){throw new IllegalArgumentException(e);}
    }
}
