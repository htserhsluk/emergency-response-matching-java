package erm;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name="role",havingValue="api")
class Gateway {
    private final Remote remote;
    Gateway(Remote remote){this.remote=remote;}

    @GetMapping("/web-config")
    Map<String,String> config(){
        return Map.of("tileUrl",System.getenv().getOrDefault("ERM_MAP_TILE_URL","https://tile.openstreetmap.org/{z}/{x}/{y}.png"),
            "attribution",System.getenv().getOrDefault("ERM_MAP_ATTRIBUTION","© OpenStreetMap contributors"));
    }
    @RequestMapping(value={"/resources","/requests","/requests/**","/resources/**","/map/locations","/match/**"},
        method={RequestMethod.GET,RequestMethod.POST,RequestMethod.PUT})
    ResponseEntity<byte[]> forward(HttpServletRequest req) throws IOException{
        String path=req.getRequestURI();
        if(!path.matches("/(requests|resources|map|match)(/[a-zA-Z0-9_-]+)*")) throw new IllegalArgumentException();
        String key=req.getHeader("Idempotency-Key");
        byte[] body=null;
        if(!req.getMethod().equals("GET")){
            Util.key(key);
            body=req.getInputStream().readNBytes(32769);
            if(body.length>32768) throw new IllegalArgumentException();
        }
        if(req.getQueryString()!=null) path+="?"+req.getQueryString();
        var response=remote.call(path,req.getMethod(),key,body);
        return ResponseEntity.status(response.statusCode()).contentType(MediaType.APPLICATION_JSON).body(response.body());
    }
}

@Component
@ConditionalOnProperty(name="role",havingValue="coordinator")
class InternalOnly extends OncePerRequestFilter {
    private final Remote remote;
    InternalOnly(Remote remote){this.remote=remote;}
    protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)
        throws IOException,ServletException{
        if(!Set.of("/health/live","/health/ready").contains(req.getRequestURI()) &&
           !remote.secret.equals(req.getHeader("X-Internal-Secret"))){ res.setStatus(403);return; }
        chain.doFilter(req,res);
    }
}

@RestController
class Health {
    private final ObjectProvider<Cluster> cluster;
    private final Remote remote;
    private final String role;
    Health(ObjectProvider<Cluster> cluster,Remote remote,@Value("${role}") String role){
        this.cluster=cluster;this.remote=remote;this.role=role;
    }
    @GetMapping("/health/live") Map<String,String> live(){return Map.of("status","UP","role",role);}
    @GetMapping("/health/ready") Map<String,String> ready(){
        cluster.ifAvailable(Cluster::ready);
        if(role.equals("api") && remote.call("/health/ready","GET",null,null).statusCode()!=200)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return live();
    }
}

@RestControllerAdvice
class Errors {
    @ExceptionHandler({IllegalArgumentException.class,org.springframework.http.converter.HttpMessageNotReadableException.class,
        org.springframework.web.bind.ServletRequestBindingException.class,org.springframework.beans.TypeMismatchException.class})
    ResponseEntity<?> bad(){return ResponseEntity.badRequest().body(Map.of("message","Invalid request or Idempotency-Key"));}
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> status(ResponseStatusException e){
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message",e.getReason()!=null?e.getReason():
             HttpStatus.valueOf(e.getStatusCode().value()).getReasonPhrase()));
    }
    @ExceptionHandler({org.springframework.dao.DataAccessException.class,org.springframework.transaction.TransactionException.class,
        org.springframework.jdbc.datasource.init.ScriptException.class})
    ResponseEntity<?> unavailable(){
        return ResponseEntity.status(503).body(Map.of("message","Storage unavailable. Retry with the same operation key."));
    }
}
